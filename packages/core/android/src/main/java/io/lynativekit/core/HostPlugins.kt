package io.lynativekit.core

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.lynx.react.bridge.JavaOnlyArray
import com.lynx.react.bridge.JavaOnlyMap
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The one place plugins reach the host through. The host sets [names] (optional) before registering modules,
 * calls [attach] from the business Activity's onCreate and [onNewIntent] from its onNewIntent; everything else
 * (lifecycle, activity results, permission prompts, global events) goes through here.
 */
object HostPlugins {
    /** Module and event names. Set before the plugins' `install` calls; defaults to the neutral table. */
    @JvmStatic
    @Volatile
    var names: HostNames = HostNames.defaults()

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<HostListener>()
    private val readers = CopyOnWriteArrayList<BundleFileReader>()
    private val requestKeys = AtomicInteger()
    @Volatile private var current: WeakReference<PluginHost>? = null
    @Volatile private var started = false
    @Volatile private var resumed = false

    /** The attached host, or null before onCreate / after onDestroy. */
    @JvmStatic
    fun host(): PluginHost? = current?.get()

    /** The attached host's Activity. */
    @JvmStatic
    fun activity(): ComponentActivity? = host()?.activity

    /** True between the host Activity's onStart and onStop. */
    @JvmStatic
    fun isVisible(): Boolean = host() != null && started

    /** True between the host Activity's onResume and onPause. */
    @JvmStatic
    fun isResumed(): Boolean = host() != null && resumed

    /**
     * Call from the business Activity's onCreate, after super.onCreate. [launchIntent] is the Intent that started
     * it (notification taps are read from it). A newer host replaces an older one.
     */
    @JvmStatic
    @JvmOverloads
    fun attach(host: PluginHost, launchIntent: Intent? = host.activity.intent) {
        val previous = current?.get()
        current = WeakReference(host)
        started = false
        resumed = false
        host.activity.lifecycle.addObserver(Observer(host))
        if (previous != null && previous !== host) listeners.forEach { safely { it.onDestroyed(previous, true) } }
        listeners.forEach { safely { it.onAttached(host) } }
        if (launchIntent != null) listeners.forEach { safely { it.onIntent(host, launchIntent, true) } }
    }

    /** Call from the business Activity's onNewIntent. */
    @JvmStatic
    fun onNewIntent(host: PluginHost, intent: Intent) {
        if (current?.get() !== host) return
        listeners.forEach { safely { it.onIntent(host, intent, false) } }
    }

    @JvmStatic
    fun addListener(listener: HostListener) {
        if (!listeners.contains(listener)) listeners.add(listener)
        host()?.let { host -> runOnMain { safely { listener.onAttached(host) } } }
    }

    @JvmStatic
    fun removeListener(listener: HostListener) {
        listeners.remove(listener)
    }

    /** Sends a global event by its code in [names] (`back`, `notifyOpen`, `rtc`, ...) with one map argument. */
    @JvmStatic
    fun emit(eventCode: String, payload: JavaOnlyMap) {
        emitNamed(names.event(eventCode), JavaOnlyArray().apply { pushMap(payload) })
    }

    /** Sends a global event with a literal name and argument list, on the main thread. */
    @JvmStatic
    fun emitNamed(name: String, params: JavaOnlyArray) {
        runOnMain { host()?.takeIf { it.hasBusinessView() }?.sendGlobalEvent(name, params) }
    }

    /** True when the host currently shows a business LynxView. */
    @JvmStatic
    fun hasBusinessView(): Boolean = host()?.hasBusinessView() == true

    /**
     * Launches [contract] on the host Activity and delivers its result once. Registered through the Activity's
     * ActivityResultRegistry without a LifecycleOwner, so it works at any time, not only before STARTED. A result that
     * arrives after the Activity was recreated is lost (the callback then gets [onUnavailable]).
     */
    @JvmStatic
    fun <I, O> launchForResult(
        contract: ActivityResultContract<I, O>,
        input: I,
        onUnavailable: () -> Unit,
        callback: (O) -> Unit,
    ) {
        runOnMain {
            val activity = activity()
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                onUnavailable()
                return@runOnMain
            }
            var launcher: ActivityResultLauncher<I>? = null
            launcher = activity.activityResultRegistry.register("lynativekit-${requestKeys.incrementAndGet()}", contract) { output ->
                launcher?.unregister()
                callback(output)
            }
            try {
                launcher.launch(input)
            } catch (_: Exception) {
                launcher.unregister()
                onUnavailable()
            }
        }
    }

    /** Asks for one runtime permission; replies true when granted. */
    @JvmStatic
    fun requestPermission(permission: String, callback: (Boolean) -> Unit) {
        launchForResult(ActivityResultContracts.RequestPermission(), permission, { callback(false) }) { granted -> callback(granted) }
    }

    /** Adds a reader for business bundle files (the resPack plugin registers the sealed hot-update version). */
    @JvmStatic
    fun addBundleFileReader(reader: BundleFileReader) {
        if (!readers.contains(reader)) readers.add(0, reader)
    }

    /** Reads [relativePath] from the registered readers, then from the APK assets. */
    @JvmStatic
    fun readBundleFile(context: android.content.Context, relativePath: String): ByteArray? {
        for (reader in readers) {
            try { reader.read(relativePath)?.let { return it } } catch (_: Exception) {}
        }
        return try { context.assets.open(relativePath).use { it.readBytes() } } catch (_: Exception) { null }
    }

    /**
     * Registers [moduleClass] with Lynx under the name [names] gives the plugin [plugin]. Plugins call this from their
     * `install`; a host that registers modules on its own LynxViewBuilder can use the module classes directly instead.
     */
    @JvmStatic
    fun registerModule(plugin: String, moduleClass: Class<out com.lynx.jsbridge.LynxModule>) {
        com.lynx.tasm.LynxEnv.inst().registerModule(names.module(plugin), moduleClass)
    }

    @JvmStatic
    fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    @JvmStatic
    fun postOnMain(delayMs: Long, block: Runnable) {
        main.postDelayed(block, delayMs)
    }

    @JvmStatic
    fun cancelOnMain(block: Runnable) {
        main.removeCallbacks(block)
    }

    private inline fun safely(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }

    private class Observer(private val host: PluginHost) : DefaultLifecycleObserver {
        private fun isCurrent() = current?.get() === host

        override fun onStart(owner: LifecycleOwner) {
            if (!isCurrent()) return
            started = true
            listeners.forEach { safely { it.onStarted(host) } }
        }

        override fun onResume(owner: LifecycleOwner) {
            if (!isCurrent()) return
            resumed = true
            listeners.forEach { safely { it.onResumed(host) } }
        }

        override fun onPause(owner: LifecycleOwner) {
            if (!isCurrent()) return
            resumed = false
            listeners.forEach { safely { it.onPaused(host) } }
        }

        override fun onStop(owner: LifecycleOwner) {
            // A replacement Activity can already be started when the old one stops.
            if (!isCurrent()) return
            started = false
            listeners.forEach { safely { it.onStopped(host) } }
        }

        override fun onDestroy(owner: LifecycleOwner) {
            owner.lifecycle.removeObserver(this)
            if (!isCurrent()) return
            val activity: Activity = host.activity
            listeners.forEach { safely { it.onDestroyed(host, activity.isFinishing || !activity.isChangingConfigurations) } }
            current = null
            started = false
            resumed = false
        }
    }
}
