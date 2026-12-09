package io.lynativekit.exit

import android.app.Activity
import androidx.activity.OnBackPressedCallback
import com.lynx.react.bridge.JavaOnlyArray
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Back key, leaving the app, reloading the page and the fallback media player (module `HostExit`).
 *
 * The system back key goes to JS first: the plugin sends the `back` event (`hostBack`) with a token, JS answers
 * `backResult(token, handled)`. An unhandled or unanswered request runs [onUnhandledBack] (default: move the task to
 * the background, like the system does at the root).
 */
object ExitPlugin {
    /** How long JS has to answer a back request. JS can be busy for a few seconds (decoding pictures). */
    @JvmStatic
    var backTimeoutMs: Long = 2_500L

    /** Set false before [install] when the host handles the back key itself. */
    @JvmStatic
    var interceptBack: Boolean = true

    /** What happens when JS did not handle the back key. */
    @JvmStatic
    var onUnhandledBack: (Activity) -> Unit = { it.moveTaskToBack(true) }

    /**
     * `reloadPage`: rebuild the page (the process and its stored data stay). Return false when it cannot; the default
     * recreates the host Activity, which must then load the app's Lynx bundle again from onCreate.
     */
    @JvmStatic
    var reloader: (Activity) -> Boolean = { activity ->
        if (!activity.isFinishing && !activity.isDestroyed) {
            activity.recreate()
            true
        } else false
    }

    private var installed = false
    private var backToken = 0
    private var backPending = false
    private val backTimeout = Runnable {
        if (backPending) {
            backPending = false
            HostPlugins.activity()?.let { onUnhandledBack(it) }
        }
    }

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("exit", ExitModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) {
                backPending = false
                HostPlugins.cancelOnMain(backTimeout)
                if (interceptBack) installBackCallback(host)
            }

            override fun onDestroyed(host: PluginHost, finishing: Boolean) {
                HostPlugins.cancelOnMain(backTimeout)
                backPending = false
                ExitModule.releasePlayer()
            }
        })
    }

    private fun installBackCallback(host: PluginHost) {
        val activity = host.activity
        activity.onBackPressedDispatcher.addCallback(activity, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (HostPlugins.host() !== host || !host.hasLynxView()) {
                    onUnhandledBack(activity)
                    return
                }
                HostPlugins.cancelOnMain(backTimeout)
                backPending = true
                val token = ++backToken
                HostPlugins.postOnMain(backTimeoutMs, backTimeout)
                host.sendGlobalEvent(HostPlugins.names.event("back"), JavaOnlyArray().apply { pushInt(token) })
            }
        })
    }

    /** JS answered back request [token]. */
    internal fun onBackResult(token: Int, handled: Boolean) {
        if (!backPending || token != backToken) return
        backPending = false
        HostPlugins.cancelOnMain(backTimeout)
        if (!handled) HostPlugins.activity()?.let { onUnhandledBack(it) }
    }
}
