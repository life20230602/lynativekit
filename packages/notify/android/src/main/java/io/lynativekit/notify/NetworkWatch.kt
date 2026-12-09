package io.lynativekit.notify

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 商店合规的系统级网络状态监听与短时收包唤醒锁：
 * 1. 使用 Android 官方 `ConnectivityManager.registerDefaultNetworkCallback` 实时感知网络恢复及 Wi-Fi/蜂窝切换，
 *    驱动存活进程内的长连接立即重连；直接复用 `onCapabilitiesChanged` 回调参数分类传输类型，零额外 Binder IPC；
 * 2. 仅在后台收到实时消息通知瞬间申请最长 3 秒的超时自动释放 `PARTIAL_WAKE_LOCK`，保证 ACK 与通知栏投递不被截断，
 *    绝不持久占锁，完全符合 Google Play Android Vitals 与国内应用商店功耗规范。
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
    @Volatile
    private var packetWakeLock: PowerManager.WakeLock? = null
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
        // 同一 networkHandle（如 VPN 隧道）下底层 Wi-Fi <-> 蜂窝切换时触发重连；单纯信号波动直接忽略。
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
        // 仅当丢失的网络仍是当前记录的默认网络时才报离线，避免切网后旧网晚到 onLost 触发多余 Binder IPC 或误报离线。
        if (!activeId.compareAndSet(handle, 0L)) return null
        transportRef.set(TRANSPORT_NONE)
        return false to false
    }

    /** 只在 keepAlive(true) 时注册，keepAlive(false) 时 [unregister]。 */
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
                            // 直接复用回调传入的 capabilities，绝不重复调用 cm.getNetworkCapabilities 发起 Binder IPC。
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
                    // 部分受限系统环境不支持默认回调时静默降级。
                }
            }
        }
    }

    /** 停止监听并清掉记下的网络状态（下次注册重新记）。 */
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

    /** 仅在后台收到新消息时申请上限 3 秒的自动超时短唤醒锁，防止系统立即休眠漏投通知。 */
    fun acquireShortPacketWake(context: Context, timeoutMs: Long = 3_000L) {
        try {
            val wl = synchronized(lock) {
                packetWakeLock ?: run {
                    val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        ?: return
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lynativekit:message_short").apply {
                        setReferenceCounted(false)
                        packetWakeLock = this
                    }
                }
            }
            wl.acquire(timeoutMs.coerceIn(500L, 5_000L))
        } catch (_: Exception) {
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
