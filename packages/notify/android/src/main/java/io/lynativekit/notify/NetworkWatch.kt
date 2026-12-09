package io.lynativekit.notify

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Default-network watch for `keepAlive`: reports loss, recovery and switches (for example Wi-Fi to cellular) as the
 * `netChanged` event, so JS can reconnect at once. Uses `ConnectivityManager.registerDefaultNetworkCallback` and
 * classifies the transport from the capabilities the callback already carries (no extra Binder calls).
 */
object NetworkWatch {
    const val TRANSPORT_NONE = 0
    const val TRANSPORT_CELLULAR = 1
    const val TRANSPORT_WIFI = 2
    const val TRANSPORT_OTHER = 3

    @Volatile
    private var registered = false
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val lastNetworkId = AtomicLong(0L)
    private val lastKnownHandle = AtomicLong(0L)
    private val lastTransport = AtomicInteger(TRANSPORT_NONE)
    private val lock = Any()

    @JvmStatic
    fun classifyTransport(hasCellular: Boolean, hasWifi: Boolean): Int = when {
        hasCellular -> TRANSPORT_CELLULAR
        hasWifi -> TRANSPORT_WIFI
        else -> TRANSPORT_OTHER
    }

    private fun classifyCapabilities(capabilities: NetworkCapabilities): Int =
        classifyTransport(
            hasCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            hasWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        )

    @JvmStatic
    fun handleAvailable(
        handle: Long,
        activeId: AtomicLong,
        knownHandle: AtomicLong,
    ): Pair<Boolean, Boolean>? {
        if (handle == 0L) return null
        val prevActive = activeId.getAndSet(handle)
        val prevKnown = knownHandle.getAndSet(handle)
        if (prevActive == handle) return null
        val switched = prevKnown != 0L && prevKnown != handle
        return true to switched
    }

    @JvmStatic
    fun handleCapabilities(
        handle: Long,
        validated: Boolean,
        transport: Int,
        activeId: AtomicLong,
        knownHandle: AtomicLong,
        transportRef: AtomicInteger,
    ): Pair<Boolean, Boolean>? {
        if (!validated || handle == 0L) return null
        val prevActive = activeId.getAndSet(handle)
        val prevKnown = knownHandle.getAndSet(handle)
        val prevTransport = transportRef.getAndSet(transport)
        if (prevActive != handle) {
            val switched = prevKnown != 0L && prevKnown != handle
            return true to switched
        }
        // Same network handle (for example a VPN) but the underlying transport changed: report a switch.
        // Plain signal changes are ignored.
        if (prevTransport != TRANSPORT_NONE && prevTransport != transport) {
            return true to true
        }
        return null
    }

    @JvmStatic
    fun handleLost(
        handle: Long,
        activeId: AtomicLong,
        transportRef: AtomicInteger,
    ): Pair<Boolean, Boolean>? {
        // Report offline only when the lost network is still the recorded default; a late onLost for the previous
        // network after a switch must not look like going offline.
        if (!activeId.compareAndSet(handle, 0L)) return null
        transportRef.set(TRANSPORT_NONE)
        return false to false
    }

    /** Registered by keepAlive(true); keepAlive(false) calls [unregister]. */
    fun register(context: Context) {
        if (registered) return
        synchronized(lock) {
            if (registered) return
            val appContext = context.applicationContext
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    val networkCallback = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            handleAvailable(network.networkHandle, lastNetworkId, lastKnownHandle)?.let { (online, switched) ->
                                emitNetwork(online = online, switched = switched)
                            }
                        }

                        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                            // Use the capabilities passed in; calling cm.getNetworkCapabilities here would add a Binder call.
                            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                            val transport = classifyCapabilities(capabilities)
                            handleCapabilities(
                                handle = network.networkHandle,
                                validated = validated,
                                transport = transport,
                                activeId = lastNetworkId,
                                knownHandle = lastKnownHandle,
                                transportRef = lastTransport,
                            )?.let { (online, switched) ->
                                emitNetwork(online = online, switched = switched)
                            }
                        }

                        override fun onLost(network: Network) {
                            handleLost(network.networkHandle, lastNetworkId, lastTransport)?.let { (online, switched) ->
                                emitNetwork(online = online, switched = switched)
                            }
                        }
                    }
                    cm.registerDefaultNetworkCallback(networkCallback)
                    callback = networkCallback
                    registered = true
                } catch (_: Exception) {
                    // Some restricted environments refuse the default-network callback: no events then.
                }
            }
        }
    }

    /** Stops watching and forgets the recorded state (the next registration starts fresh). */
    fun unregister(context: Context) {
        synchronized(lock) {
            val current = callback ?: return
            callback = null
            registered = false
            lastNetworkId.set(0L)
            lastKnownHandle.set(0L)
            lastTransport.set(TRANSPORT_NONE)
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            try { cm.unregisterNetworkCallback(current) } catch (_: Exception) {}
        }
    }

    private fun emitNetwork(online: Boolean, switched: Boolean) {
        val payload = JavaOnlyMap().apply {
            putBoolean("online", online)
            putBoolean("switched", switched)
        }
        HostPlugins.emit("netChanged", payload)
    }
}
