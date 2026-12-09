package io.lynativekit.call

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Call media in the system Android WebView (WebRTC) running the Agora web SDK `agora-rtc-sdk-ng.min.js`:
 * - no native Agora SDK is linked (no `libagora*.so` in the APK);
 * - the HTML controller and the web SDK are served locally by intercepting the virtual secure origin
 *   `https://rtc-host.invalid/` (the SDK is read with core's HostPlugins.readBundleFile: registered readers first,
 *   such as the resPack plugin's sealed version, then the APK assets);
 * - `WebChromeClient.onPermissionRequest` grants WebRTC capture only when the runtime microphone / camera
 *   permission is already granted;
 * - one `WebView` moves between the hidden voice container, the local preview and remote full screen with local
 *   picture-in-picture.
 */
internal object RtcWebHost {
    private const val TAG = "RtcWebView"
    private const val ORIGIN_SCHEME = "https"
    private const val ORIGIN_HOST = "rtc-host.invalid"
    private const val INDEX_URL = "$ORIGIN_SCHEME://$ORIGIN_HOST/index.html"
    private val SDK_REL_PATH get() = CallPlugin.sdkPath

    internal interface SurfaceBinding {
        val isLocal: Boolean
        val remoteUid: Long
        val hostView: FrameLayout
    }

    private class PassThroughWebView(context: Context, private val isActive: () -> Boolean) : WebView(context) {
        init {
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            isLongClickable = false
            setBackgroundColor(Color.TRANSPARENT)
        }

        override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent?): Boolean = false

        override fun onWindowVisibilityChanged(visibility: Int) {
            // While a call runs in the background (with CallService), keep WebRTC audio and timers from being suspended.
            super.onWindowVisibilityChanged(if (isActive() && visibility != View.VISIBLE) View.VISIBLE else visibility)
        }
    }

    private class SessionHolder(
        val sessionId: Int,
        val appContext: Context,
        val contextWrapper: MutableContextWrapper,
        val webView: WebView,
    ) {
        var pageReady = false
        var callJoined = false
        var disposed = false
        val pendingWhenReady = ArrayList<() -> Unit>()
        val callbacks = HashMap<Int, (Boolean, Int, String) -> Unit>()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // AudioManager can wait for the hardware route. Keep enter, switch and restore in call order.
    private val audioRoutes = Executors.newSingleThreadExecutor { Thread(it, "RtcAudioRoute") }
    private val nextSessionId = AtomicInteger(1)
    private val nextReqId = AtomicInteger(1)
    private val surfaces = CopyOnWriteArrayList<SurfaceBinding>()
    private val posterBitmap: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }

    private var currentSession: SessionHolder? = null
    private var currentAppId: String? = null
    private var videoEnabled = false
    private var speakerEnabled = false
    private var previousAudioMode: Int? = null
    private var parkingHostActivity: Activity? = null
    private var parkingContainer: FrameLayout? = null

    fun initialize(context: Context, appId: String, done: (Boolean, Int, String, Int?) -> Unit) {
        runOnMain {
            val appCtx = context.applicationContext
            val existing = currentSession
            if (existing != null && !existing.disposed && currentAppId == appId) {
                invokeJs(existing, "initialize", JSONObject().put("appId", appId)) { ok, code, msg ->
                    done(ok, code, msg, existing.sessionId)
                }
                return@runOnMain
            }
            releaseInternal()
            val session = try {
                createSession(appCtx)
            } catch (t: Throwable) {
                Log.e(TAG, "create WebView failed", t)
                done(false, -1, t.message ?: "webview", null)
                return@runOnMain
            }
            currentSession = session
            currentAppId = appId
            videoEnabled = false
            speakerEnabled = false
            syncSurfacesOnMain()
            invokeJs(session, "initialize", JSONObject().put("appId", appId)) { ok, code, msg ->
                if (!ok && currentSession === session) {
                    releaseInternal()
                }
                done(ok, code, msg, session.sessionId)
            }
        }
    }

    fun configureVideo(video: Boolean, done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession
            if (session == null || session.disposed) {
                done(false, -3, "engine")
                return@runOnMain
            }
            videoEnabled = video
            speakerEnabled = video
            invokeJs(session, "configureVideo", JSONObject().put("video", video)) { ok, code, msg ->
                syncSurfacesOnMain()
                done(ok, code, msg)
            }
        }
    }

    fun join(
        context: Context,
        token: String,
        channel: String,
        uid: Long,
        account: String?,
        done: (Boolean, Int, String) -> Unit,
    ) {
        runOnMain {
            val session = currentSession
            if (session == null || session.disposed) {
                done(false, -3, "engine")
                return@runOnMain
            }
            val appCtx = context.applicationContext
            val payload = JSONObject()
                .put("token", token)
                .put("channel", channel)
                .put("video", videoEnabled)
            if (!account.isNullOrEmpty()) {
                payload.put("account", account)
            } else {
                payload.put("uid", uid and 0xFFFFFFFFL)
            }
            val speaker = speakerEnabled
            routeAudio({ enterCommunicationAudio(appCtx, speaker) }) {
                if (currentSession !== session) return@routeAudio done(false, -5, "released")
                CallService.start(appCtx)
                session.callJoined = true
                invokeJs(session, "join", payload) { ok, code, msg ->
                    if (currentSession === session) {
                        if (ok) {
                            val selectedSpeaker = speakerEnabled
                            routeAudio({ applySpeakerphone(appCtx, selectedSpeaker) })
                            syncSurfacesOnMain()
                        } else {
                            session.callJoined = false
                            CallService.stop(appCtx)
                            routeAudio({ restoreAudioMode(appCtx) })
                        }
                    }
                    done(ok, code, msg)
                }
            }
        }
    }

    fun leave(done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            releaseInternal()
            done(true, 0, "")
        }
    }

    fun enableMicrophone(enabled: Boolean, done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession ?: return@runOnMain done(false, -3, "engine")
            invokeJs(session, "enableMicrophone", JSONObject().put("enabled", enabled), done)
        }
    }

    fun setSpeakerphone(context: Context, enabled: Boolean, done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession ?: return@runOnMain done(false, -3, "engine")
            if (session.disposed) return@runOnMain done(false, -3, "engine")
            speakerEnabled = enabled
            val appCtx = context.applicationContext
            routeAudio({ applySpeakerphone(appCtx, enabled) }) {
                if (currentSession !== session) return@routeAudio done(false, -5, "released")
                emit(session.sessionId, "audioRoute") { putInt("routing", if (enabled) 3 else 1) }
                done(true, 0, "")
            }
        }
    }

    fun enableCamera(enabled: Boolean, done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession ?: return@runOnMain done(false, -3, "engine")
            invokeJs(session, "enableCamera", JSONObject().put("enabled", enabled)) { ok, code, msg ->
                syncSurfacesOnMain()
                done(ok, code, msg)
            }
        }
    }

    fun switchCamera(done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession ?: return@runOnMain done(false, -3, "engine")
            invokeJs(session, "switchCamera", JSONObject(), done)
        }
    }

    fun renewToken(token: String, done: (Boolean, Int, String) -> Unit) {
        runOnMain {
            val session = currentSession ?: return@runOnMain done(false, -3, "engine")
            invokeJs(session, "renewToken", JSONObject().put("token", token), done)
        }
    }

    fun registerSurface(surface: SurfaceBinding) {
        if (!surfaces.contains(surface)) {
            surfaces.add(surface)
        }
        runOnMain { syncSurfacesOnMain() }
    }

    fun updateSurface() {
        runOnMain { syncSurfacesOnMain() }
    }

    fun unregisterSurface(surface: SurfaceBinding) {
        surfaces.remove(surface)
        runOnMain { syncSurfacesOnMain() }
    }

    fun onActivityDestroyed(activity: Activity) {
        runOnMain {
            val session = currentSession
            if (session != null && session.contextWrapper.baseContext === activity) {
                session.contextWrapper.baseContext = session.appContext
            }
            if (parkingHostActivity === activity) {
                (parkingContainer?.parent as? ViewGroup)?.removeView(parkingContainer)
                parkingContainer = null
                parkingHostActivity = null
                syncSurfacesOnMain()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSession(appContext: Context): SessionHolder {
        val topActivity = HostPlugins.activity()
        val wrapper = MutableContextWrapper(topActivity ?: appContext)
        val id = nextSessionId.getAndIncrement()
        lateinit var holder: SessionHolder
        val webView = PassThroughWebView(wrapper) { holder.callJoined && !holder.disposed }
        holder = SessionHolder(id, appContext, wrapper, webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }

        webView.addJavascriptInterface(JsBridge(id), "HostRtcBridge")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                mainHandler.post {
                    if (holder.disposed) {
                        try { request.deny() } catch (_: Exception) {}
                        return@post
                    }
                    val origin = request.origin
                    if (origin == null || origin.scheme != ORIGIN_SCHEME || origin.host != ORIGIN_HOST) {
                        try { request.deny() } catch (_: Exception) {}
                        return@post
                    }
                    val granted = ArrayList<String>()
                    for (res in request.resources) {
                        when (res) {
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                                if (hasPermission(appContext, Manifest.permission.RECORD_AUDIO)) {
                                    granted.add(res)
                                }
                            }
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                                if (hasPermission(appContext, Manifest.permission.CAMERA)) {
                                    granted.add(res)
                                }
                            }
                        }
                    }
                    try {
                        if (granted.isNotEmpty()) request.grant(granted.toTypedArray()) else request.deny()
                    } catch (_: Exception) {}
                }
            }

            override fun getDefaultVideoPoster(): Bitmap = posterBitmap

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.w(TAG, "WebRTC JS [${consoleMessage.lineNumber()}]: ${consoleMessage.message()}")
                }
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.scheme != ORIGIN_SCHEME || url.host != ORIGIN_HOST) return null
                return when (url.path) {
                    "/", "/index.html" -> WebResourceResponse(
                        "text/html",
                        "UTF-8",
                        200,
                        "OK",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(RTC_PAGE_HTML.toByteArray(Charsets.UTF_8)),
                    )
                    "/agora-rtc-sdk-ng.min.js" -> {
                        val stream = openSdkStream(appContext)
                            ?: return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                404,
                                "Not Found",
                                mapOf("Cache-Control" to "no-store"),
                                ByteArrayInputStream(ByteArray(0)),
                            )
                        WebResourceResponse(
                            "application/javascript",
                            "UTF-8",
                            200,
                            "OK",
                            mapOf("Cache-Control" to "no-store"),
                            stream,
                        )
                    }
                    else -> WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        204,
                        "No Content",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
            }
        }

        webView.loadUrl(INDEX_URL)
        return holder
    }

    private fun openSdkStream(appContext: Context): InputStream? {
        val bytes = HostPlugins.readBundleFile(appContext, SDK_REL_PATH)
        if (bytes == null) Log.e(TAG, "Missing $SDK_REL_PATH in the bundle readers and APK assets")
        return bytes?.inputStream()
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun invokeJs(
        session: SessionHolder,
        method: String,
        args: JSONObject,
        done: (Boolean, Int, String) -> Unit,
    ) {
        if (session.disposed) {
            done(false, -3, "disposed")
            return
        }
        val action = {
            if (session.disposed) {
                done(false, -3, "disposed")
            } else {
                val reqId = nextReqId.getAndIncrement()
                session.callbacks[reqId] = done
                val methodQuoted = JSONObject.quote(method)
                val argsLiteral = args.toString()
                val script = "window.__hostRtc && window.__hostRtc.invoke($reqId, $methodQuoted, $argsLiteral);"
                session.webView.evaluateJavascript(script) { result ->
                    if (result == "null" || result == null) {
                        // When the SDK script failed to load, __hostRtc does not exist: fail now instead of leaving the callback hanging.
                        session.webView.evaluateJavascript("Boolean(window.__hostRtc)") { exists ->
                            if (exists != "true") {
                                session.callbacks.remove(reqId)?.invoke(false, -4, "sdk_not_loaded")
                            }
                        }
                    }
                }
            }
        }
        if (session.pageReady) action() else session.pendingWhenReady.add(action)
    }

    private fun releaseInternal() {
        val session = currentSession ?: return
        currentSession = null
        currentAppId = null
        videoEnabled = false
        speakerEnabled = false

        val appCtx = session.appContext
        session.disposed = true
        session.callJoined = false

        val pendingCallbacks = HashMap(session.callbacks)
        session.callbacks.clear()
        session.pendingWhenReady.clear()
        for ((_, cb) in pendingCallbacks) {
            try { cb(false, -5, "released") } catch (_: Exception) {}
        }

        CallService.stop(appCtx)
        routeAudio({ restoreAudioMode(appCtx) })

        val retiredView = session.webView
        var cleaned = false
        val destroyRetired = Runnable {
            if (cleaned) return@Runnable
            cleaned = true
            try {
                (retiredView.parent as? ViewGroup)?.removeView(retiredView)
                session.contextWrapper.baseContext = appCtx
                retiredView.removeJavascriptInterface("HostRtcBridge")
                retiredView.webChromeClient = null
                retiredView.loadUrl("about:blank")
                retiredView.destroy()
            } catch (_: Exception) {}
            removeParkingContainerIfIdle()
        }

        if (session.pageReady) {
            try {
                retiredView.evaluateJavascript("window.__hostRtc && window.__hostRtc.dispose();") {
                    mainHandler.postDelayed(destroyRetired, 220L)
                }
                mainHandler.postDelayed(destroyRetired, 800L)
            } catch (_: Exception) {
                destroyRetired.run()
            }
        } else {
            destroyRetired.run()
        }
    }

    private fun syncSurfacesOnMain() {
        val session = currentSession ?: run {
            removeParkingContainerIfIdle()
            return
        }
        if (session.disposed) return

        val topActivity = HostPlugins.activity()
        if (topActivity != null && !topActivity.isFinishing && !topActivity.isDestroyed) {
            session.contextWrapper.baseContext = topActivity
        }

        val activeRemote = surfaces.lastOrNull { !it.isLocal && it.remoteUid > 0L && it.hostView.isAttachedToWindow }
        val activeLocal = surfaces.lastOrNull { it.isLocal && it.hostView.isAttachedToWindow }

        val targetParent: ViewGroup? = when {
            activeRemote != null -> activeRemote.hostView
            activeLocal != null -> activeLocal.hostView
            else -> ensureParkingContainer(topActivity)
        }

        val webView = session.webView
        if (targetParent != null && webView.parent !== targetParent) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            targetParent.addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        val layoutPayload = JSONObject()
        when {
            activeRemote != null -> {
                val rw = activeRemote.hostView.width
                val rh = activeRemote.hostView.height
                val lw = activeLocal?.hostView?.width ?: 0
                val lh = activeLocal?.hostView?.height ?: 0
                if (activeLocal != null && rw > 0 && rh > 0 && lw > 0 && lh > 0) {
                    val rLoc = IntArray(2)
                    val lLoc = IntArray(2)
                    activeRemote.hostView.getLocationInWindow(rLoc)
                    activeLocal.hostView.getLocationInWindow(lLoc)
                    layoutPayload
                        .put("mode", "dual")
                        .put("remoteUid", activeRemote.remoteUid)
                        .put("leftPct", (lLoc[0] - rLoc[0]).toDouble() * 100.0 / rw.toDouble())
                        .put("topPct", (lLoc[1] - rLoc[1]).toDouble() * 100.0 / rh.toDouble())
                        .put("widthPct", lw.toDouble() * 100.0 / rw.toDouble())
                        .put("heightPct", lh.toDouble() * 100.0 / rh.toDouble())
                } else {
                    layoutPayload
                        .put("mode", "remote")
                        .put("remoteUid", activeRemote.remoteUid)
                }
            }
            activeLocal != null -> {
                layoutPayload.put("mode", "local")
            }
            else -> {
                layoutPayload.put("mode", "parked")
            }
        }

        val applyLayout = {
            if (!session.disposed) {
                session.webView.evaluateJavascript(
                    "window.__hostRtc && window.__hostRtc.syncLayout(${layoutPayload});",
                    null,
                )
            }
        }
        if (session.pageReady) applyLayout() else session.pendingWhenReady.add(applyLayout)
    }

    private fun ensureParkingContainer(activity: Activity?): FrameLayout? {
        val act = activity?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return null
        val existing = parkingContainer
        if (existing != null && parkingHostActivity === act && existing.isAttachedToWindow) {
            return existing
        }
        (existing?.parent as? ViewGroup)?.removeView(existing)
        val root = act.findViewById<ViewGroup>(android.R.id.content) ?: return null
        val container = FrameLayout(act).apply {
            alpha = 0.01f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        root.addView(container, FrameLayout.LayoutParams(1, 1))
        parkingHostActivity = act
        parkingContainer = container
        return container
    }

    private fun removeParkingContainerIfIdle() {
        if (currentSession != null) return
        val container = parkingContainer ?: return
        if (container.childCount == 0) {
            (container.parent as? ViewGroup)?.removeView(container)
            parkingContainer = null
            parkingHostActivity = null
        }
    }

    private fun routeAudio(action: () -> Unit, after: (() -> Unit)? = null) {
        audioRoutes.execute {
            try {
                action()
            } catch (e: Exception) {
                Log.w(TAG, "Audio route update failed", e)
            } finally {
                if (after != null) mainHandler.post { after() }
            }
        }
    }

    private fun enterCommunicationAudio(appContext: Context, speaker: Boolean) {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (previousAudioMode == null) {
            previousAudioMode = am.mode
        }
        try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
        } catch (_: Exception) {}
        applySpeakerphone(appContext, speaker)
    }

    private fun applySpeakerphone(appContext: Context, enabled: Boolean) {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val targetTypes = if (enabled) {
                    setOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                } else {
                    setOf(
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_USB_HEADSET,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                    )
                }
                val device = am.availableCommunicationDevices.firstOrNull { it.type in targetTypes }
                if (device != null && am.setCommunicationDevice(device)) {
                    return
                }
            } catch (_: Exception) {}
        }
        try {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = enabled
        } catch (_: Exception) {}
    }

    private fun restoreAudioMode(appContext: Context) {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { am.clearCommunicationDevice() } catch (_: Exception) {}
        }
        try {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            previousAudioMode?.let { am.mode = it }
        } catch (_: Exception) {}
        previousAudioMode = null
    }

    private fun emit(sessionId: Int, type: String, fill: JavaOnlyMap.() -> Unit = {}) {
        HostPlugins.emit("rtc", JavaOnlyMap().apply {
            putString("type", type)
            putString("engineId", sessionId.toString())
            fill()
        })
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private class JsBridge(private val ownerSessionId: Int) {
        @JavascriptInterface
        fun onPageReady() {
            runOnMain {
                val session = currentSession
                if (session == null || session.sessionId != ownerSessionId || session.disposed) return@runOnMain
                session.pageReady = true
                val tasks = ArrayList(session.pendingWhenReady)
                session.pendingWhenReady.clear()
                for (task in tasks) task()
            }
        }

        @JavascriptInterface
        fun onResult(reqId: Int, ok: Boolean, code: Int, message: String?) {
            runOnMain {
                val session = currentSession
                if (session == null || session.sessionId != ownerSessionId || session.disposed) return@runOnMain
                session.callbacks.remove(reqId)?.invoke(ok, code, message ?: "")
            }
        }

        @JavascriptInterface
        fun onEvent(json: String?) {
            if (json.isNullOrEmpty()) return
            runOnMain {
                val session = currentSession
                if (session == null || session.sessionId != ownerSessionId || session.disposed) return@runOnMain
                val obj = try { JSONObject(json) } catch (_: Exception) { return@runOnMain }
                val type = obj.optString("type", "")
                if (type.isEmpty()) return@runOnMain
                emit(ownerSessionId, type) {
                    if (obj.has("channel")) putString("channel", obj.optString("channel", ""))
                    if (obj.has("uid")) putDouble("uid", obj.optDouble("uid", 0.0))
                    if (obj.has("reason")) putInt("reason", obj.optInt("reason", 0))
                    if (obj.has("state")) putInt("state", obj.optInt("state", 0))
                    if (obj.has("code")) putInt("code", obj.optInt("code", -1))
                    if (obj.has("routing")) putInt("routing", obj.optInt("routing", 0))
                    if (obj.has("muted")) putBoolean("muted", obj.optBoolean("muted", false))
                }
            }
        }
    }

    private const val RTC_PAGE_HTML = """<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  html, body {
    margin: 0;
    padding: 0;
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: transparent;
    user-select: none;
    -webkit-user-select: none;
  }
  #stage {
    position: relative;
    width: 100%;
    height: 100%;
    overflow: hidden;
    background: transparent;
  }
  #remote-player, #local-player {
    position: absolute;
    overflow: hidden;
    background: #172b4d;
    opacity: 0;
    pointer-events: none;
  }
  #remote-player {
    left: 0;
    top: 0;
    width: 100%;
    height: 100%;
    z-index: 1;
  }
  #local-player {
    left: 0;
    top: 0;
    width: 100%;
    height: 100%;
    z-index: 2;
    border-radius: 16px;
  }
  #remote-player video, #local-player video {
    width: 100% !important;
    height: 100% !important;
    object-fit: cover !important;
  }
</style>
<script src="/agora-rtc-sdk-ng.min.js"></script>
</head>
<body>
<div id="stage">
  <div id="remote-player"></div>
  <div id="local-player"></div>
</div>
<script>
(function () {
  'use strict';
  var bridge = window.HostRtcBridge;
  function sendEvent(payload) {
    try { bridge && bridge.onEvent(JSON.stringify(payload)); } catch (_) {}
  }
  function sendResult(reqId, ok, code, message) {
    try { bridge && bridge.onResult(reqId, !!ok, code | 0, String(message || '')); } catch (_) {}
  }

  if (typeof window.AgoraRTC === 'undefined') {
    window.__hostRtc = {
      invoke: function (reqId) { sendResult(reqId, false, -4, 'AgoraRTC_missing'); },
      syncLayout: function () {},
      dispose: function () {}
    };
    try { bridge && bridge.onPageReady(); } catch (_) {}
    return;
  }

  var AgoraRTC = window.AgoraRTC;
  try {
    AgoraRTC.setLogLevel(2);
    if (typeof AgoraRTC.disableLogUpload === 'function') AgoraRTC.disableLogUpload();
  } catch (_) {}

  var remoteEl = document.getElementById('remote-player');
  var localEl = document.getElementById('local-player');

  var client = null;
  var currentAppId = '';
  var videoMode = false;
  var micEnabled = true;
  var cameraEnabled = true;
  var facingMode = 'user';
  var currentCameraDeviceId = '';
  var localAudioTrack = null;
  var localVideoTrack = null;
  var audioPublished = false;
  var videoPublished = false;
  var joined = false;
  var disposing = false;
  var epoch = 0;

  var rawToNumUid = new Map();
  var numToRawUid = new Map();
  var remoteVideoTracks = new Map();
  var remoteAudioTracks = new Map();
  var layoutState = { mode: 'parked', remoteUid: 0, leftPct: 0, topPct: 0, widthPct: 100, heightPct: 100 };
  var playingRemoteUid = 0;

  function registerUid(raw) {
    var key = String(raw);
    if (rawToNumUid.has(key)) return rawToNumUid.get(key);
    var num = 0;
    if (typeof raw === 'number' && isFinite(raw) && raw > 0) {
      num = (raw >>> 0) || 1;
    } else if (/^[0-9]{1,20}$/.test(key)) {
      for (var i = 0; i < key.length; i++) {
        num = (num * 10 + (key.charCodeAt(i) - 48)) % 4294967296;
      }
      if (num === 0) num = 1;
    } else {
      var h = 2166136261;
      for (var j = 0; j < key.length; j++) {
        h ^= key.charCodeAt(j);
        h = Math.imul(h, 16777619);
      }
      num = (h >>> 0) || 1;
    }
    while (numToRawUid.has(num) && String(numToRawUid.get(num)) !== key) {
      num = ((num + 1) >>> 0) || 1;
    }
    rawToNumUid.set(key, num);
    numToRawUid.set(num, raw);
    return num;
  }

  function resumeVideos() {
    var videos = document.querySelectorAll('video');
    for (var i = 0; i < videos.length; i++) {
      var v = videos[i];
      if (v && v.paused) {
        try { v.play().catch(function () {}); } catch (_) {}
      }
    }
  }

  function applyLayout() {
    var mode = layoutState.mode;
    if (mode === 'dual') {
      remoteEl.style.opacity = '1';
      remoteEl.style.zIndex = '1';
      localEl.style.left = layoutState.leftPct + '%';
      localEl.style.top = layoutState.topPct + '%';
      localEl.style.width = layoutState.widthPct + '%';
      localEl.style.height = layoutState.heightPct + '%';
      localEl.style.borderRadius = '16px';
      localEl.style.opacity = (videoMode && cameraEnabled && localVideoTrack) ? '1' : '0';
      localEl.style.zIndex = '2';
    } else if (mode === 'remote') {
      remoteEl.style.opacity = '1';
      remoteEl.style.zIndex = '1';
      localEl.style.opacity = '0';
      localEl.style.zIndex = '0';
    } else if (mode === 'local') {
      remoteEl.style.opacity = '0';
      remoteEl.style.zIndex = '0';
      localEl.style.left = '0%';
      localEl.style.top = '0%';
      localEl.style.width = '100%';
      localEl.style.height = '100%';
      localEl.style.borderRadius = '16px';
      localEl.style.opacity = (videoMode && cameraEnabled && localVideoTrack) ? '1' : '0';
      localEl.style.zIndex = '2';
    } else {
      remoteEl.style.opacity = '0';
      localEl.style.opacity = '0';
    }

    var targetUid = (mode === 'dual' || mode === 'remote') ? (layoutState.remoteUid >>> 0) : 0;
    if (targetUid > 0 && remoteVideoTracks.has(targetUid)) {
      var rTrack = remoteVideoTracks.get(targetUid);
      if (playingRemoteUid !== targetUid || !rTrack.isPlaying) {
        playingRemoteUid = targetUid;
        try { rTrack.play(remoteEl, { fit: 'cover' }); } catch (_) {}
      }
    }
    if (videoMode && cameraEnabled && localVideoTrack && (mode === 'local' || mode === 'dual')) {
      if (!localVideoTrack.isPlaying) {
        try { localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' }); } catch (_) {}
      }
    }
    resumeVideos();
  }

  function closeTracks() {
    if (localVideoTrack) {
      try { localVideoTrack.stop(); } catch (_) {}
      try { localVideoTrack.close(); } catch (_) {}
      localVideoTrack = null;
    }
    if (localAudioTrack) {
      try { localAudioTrack.stop(); } catch (_) {}
      try { localAudioTrack.close(); } catch (_) {}
      localAudioTrack = null;
    }
    remoteVideoTracks.clear();
    remoteAudioTracks.clear();
    playingRemoteUid = 0;
    audioPublished = false;
    videoPublished = false;
  }

  async function teardownClient() {
    var prev = client;
    client = null;
    joined = false;
    closeTracks();
    if (prev) {
      try { prev.removeAllListeners(); } catch (_) {}
      try { await prev.leave(); } catch (_) {}
    }
  }

  function attachClientListeners(c, myEpoch) {
    c.on('user-joined', function (user) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      sendEvent({ type: 'userJoined', uid: uid });
    });

    c.on('user-left', function (user, reason) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      remoteVideoTracks.delete(uid);
      remoteAudioTracks.delete(uid);
      if (playingRemoteUid === uid) playingRemoteUid = 0;
      var reasonCode = reason === 'ServerTimeOut' ? 1 : reason === 'BecomeAudience' ? 2 : 0;
      sendEvent({ type: 'userOffline', uid: uid, reason: reasonCode });
    });

    c.on('user-published', async function (user, mediaType) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      try {
        await c.subscribe(user, mediaType);
      } catch (_) {
        return;
      }
      if (disposing || myEpoch !== epoch) return;
      if (mediaType === 'audio' && user.audioTrack) {
        remoteAudioTracks.set(uid, user.audioTrack);
        try { user.audioTrack.play(); } catch (_) {}
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: false });
      } else if (mediaType === 'video' && user.videoTrack) {
        remoteVideoTracks.set(uid, user.videoTrack);
        playingRemoteUid = uid;
        try { user.videoTrack.play(remoteEl, { fit: 'cover' }); } catch (_) {}
        applyLayout();
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 2, reason: 6 });
      }
    });

    c.on('user-unpublished', function (user, mediaType) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(user.uid);
      if (mediaType === 'audio') {
        remoteAudioTracks.delete(uid);
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: true });
      } else if (mediaType === 'video') {
        remoteVideoTracks.delete(uid);
        if (playingRemoteUid === uid) playingRemoteUid = 0;
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 0, reason: 5 });
      }
    });

    c.on('user-info-updated', function (rawUid, msg) {
      if (disposing || myEpoch !== epoch) return;
      var uid = registerUid(rawUid);
      if (msg === 'mute-audio') {
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: true });
      } else if (msg === 'unmute-audio') {
        sendEvent({ type: 'userMuteAudio', uid: uid, muted: false });
      } else if (msg === 'mute-video' || msg === 'disable-local-video') {
        sendEvent({ type: 'remoteVideoState', uid: uid, state: 0, reason: 5 });
      } else if (msg === 'unmute-video' || msg === 'enable-local-video') {
        if (remoteVideoTracks.has(uid)) {
          sendEvent({ type: 'remoteVideoState', uid: uid, state: 2, reason: 6 });
        }
      }
    });

    c.on('connection-state-change', function (curState, revState, reason) {
      if (disposing || myEpoch !== epoch) return;
      if (curState === 'DISCONNECTED' && (!reason || reason === 'LEAVE')) return;
      var fatalReasons = {
        UID_BANNED: 1,
        IP_BANNED: 1,
        CHANNEL_BANNED: 1,
        SERVER_ERROR: 1,
        JOIN_FAILED: 1,
        CERT_INVALID: 1
      };
      var stateCode = curState === 'CONNECTING' ? 2
        : curState === 'CONNECTED' ? 3
        : curState === 'RECONNECTING' ? 4
        : (curState === 'DISCONNECTED' && reason && fatalReasons[reason]) ? 5 : 1;
      sendEvent({ type: 'connectionState', state: stateCode, reason: 0 });
      if (curState === 'DISCONNECTED' && revState === 'RECONNECTING' && reason !== 'LEAVE') {
        sendEvent({ type: 'connectionLost' });
      }
    });

    c.on('token-privilege-will-expire', function () {
      if (!disposing && myEpoch === epoch) sendEvent({ type: 'tokenWillExpire' });
    });

    c.on('token-privilege-did-expire', function () {
      if (!disposing && myEpoch === epoch) sendEvent({ type: 'requestToken' });
    });
  }

  async function ensureVideoTrack() {
    if (localVideoTrack) return localVideoTrack;
    try {
      localVideoTrack = await AgoraRTC.createCameraVideoTrack({
        encoderConfig: { width: 640, height: 480, frameRate: 15 },
        facingMode: facingMode
      });
    } catch (_) {
      localVideoTrack = await AgoraRTC.createCameraVideoTrack({
        encoderConfig: { width: 640, height: 480, frameRate: 15 }
      });
    }
    try {
      var trackMedia = localVideoTrack.getMediaStreamTrack && localVideoTrack.getMediaStreamTrack();
      var settings = trackMedia && trackMedia.getSettings ? trackMedia.getSettings() : null;
      if (settings && settings.deviceId) currentCameraDeviceId = settings.deviceId;
    } catch (_) {}
    return localVideoTrack;
  }

  var queue = Promise.resolve();

  function enqueue(reqId, fn) {
    queue = queue.then(async function () {
      if (disposing) {
        sendResult(reqId, false, -5, 'disposed');
        return;
      }
      try {
        await fn();
        sendResult(reqId, true, 0, '');
      } catch (err) {
        var msg = (err && (err.message || err.code)) ? String(err.message || err.code) : 'rtc_error';
        sendResult(reqId, false, -1, msg);
      }
    });
  }

  var handlers = {
    initialize: async function (args) {
      var appId = String(args.appId || '').trim();
      if (!appId) throw new Error('appId');
      if (client && currentAppId === appId) return;
      epoch += 1;
      var myEpoch = epoch;
      await teardownClient();
      rawToNumUid.clear();
      numToRawUid.clear();
      currentAppId = appId;
      videoMode = false;
      micEnabled = true;
      cameraEnabled = true;
      facingMode = 'user';
      client = AgoraRTC.createClient({ mode: 'rtc', codec: 'vp8' });
      attachClientListeners(client, myEpoch);
    },

    configureVideo: async function (args) {
      if (!client) throw new Error('engine');
      var enable = !!args.video;
      videoMode = enable;
      cameraEnabled = enable;
      if (enable) {
        try {
          var vTrack = await ensureVideoTrack();
          vTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
          applyLayout();
          sendEvent({ type: 'localVideoState', state: 1, reason: 0 });
        } catch (_) {
          // Devices without a camera (emulators) still join, as the native startPreview did.
          sendEvent({ type: 'localVideoState', state: 3, reason: 4 });
        }
      } else {
        if (localVideoTrack) {
          if (joined && videoPublished && client) {
            try { await client.unpublish([localVideoTrack]); } catch (_) {}
            videoPublished = false;
          }
          try { localVideoTrack.stop(); } catch (_) {}
          try { localVideoTrack.close(); } catch (_) {}
          localVideoTrack = null;
        }
        applyLayout();
      }
    },

    join: async function (args) {
      if (!client || !currentAppId) throw new Error('engine');
      var myEpoch = epoch;
      var channel = String(args.channel || '');
      if (!channel) throw new Error('channel');
      var token = args.token ? String(args.token) : null;
      var joinUid = (typeof args.account === 'string' && args.account.length > 0)
        ? args.account
        : (typeof args.uid === 'number' ? (args.uid >>> 0) : null);

      if (!localAudioTrack) {
        localAudioTrack = await AgoraRTC.createMicrophoneAudioTrack();
      }
      if (videoMode && cameraEnabled && !localVideoTrack) {
        try { await ensureVideoTrack(); } catch (_) {}
      }
      if (disposing || myEpoch !== epoch) throw new Error('cancelled');

      var assignedUid = await client.join(currentAppId, channel, token, joinUid);
      if (disposing || myEpoch !== epoch) throw new Error('cancelled');
      joined = true;
      var numericSelfUid = registerUid(assignedUid);

      var toPublish = [];
      if (localAudioTrack) {
        await localAudioTrack.setMuted(!micEnabled);
        toPublish.push(localAudioTrack);
        audioPublished = true;
      }
      if (videoMode && cameraEnabled && localVideoTrack) {
        await localVideoTrack.setMuted(false);
        localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
        toPublish.push(localVideoTrack);
        videoPublished = true;
      }
      if (toPublish.length > 0) {
        await client.publish(toPublish);
      }
      applyLayout();
      sendEvent({ type: 'joinSuccess', channel: channel, uid: numericSelfUid });
    },

    enableMicrophone: async function (args) {
      if (!client) throw new Error('engine');
      micEnabled = !!args.enabled;
      if (localAudioTrack) {
        await localAudioTrack.setMuted(!micEnabled);
      }
    },

    enableCamera: async function (args) {
      if (!client) throw new Error('engine');
      var enable = !!args.enabled;
      cameraEnabled = enable;
      if (!videoMode) return;
      if (enable) {
        var vTrack = await ensureVideoTrack();
        if (joined && !videoPublished) {
          await vTrack.setMuted(false);
          await client.publish([vTrack]);
          videoPublished = true;
        } else {
          await vTrack.setMuted(false);
        }
        vTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
        applyLayout();
        sendEvent({ type: 'localVideoState', state: 2, reason: 0 });
      } else {
        if (localVideoTrack) {
          await localVideoTrack.setMuted(true);
        }
        applyLayout();
        sendEvent({ type: 'localVideoState', state: 0, reason: 3 });
      }
    },

    switchCamera: async function () {
      if (!client) throw new Error('engine');
      facingMode = facingMode === 'user' ? 'environment' : 'user';
      if (!localVideoTrack) return;
      var switched = false;
      try {
        var cameras = await AgoraRTC.getCameras(true);
        if (cameras && cameras.length >= 2) {
          var idx = -1;
          for (var i = 0; i < cameras.length; i++) {
            if (cameras[i].deviceId === currentCameraDeviceId) { idx = i; break; }
          }
          var nextCam = cameras[(idx + 1) % cameras.length];
          if (nextCam && nextCam.deviceId) {
            await localVideoTrack.setDevice(nextCam.deviceId);
            currentCameraDeviceId = nextCam.deviceId;
            switched = true;
          }
        }
      } catch (_) {}
      if (!switched) {
        try {
          await localVideoTrack.setDevice({ facingMode: facingMode });
        } catch (_) {}
      }
      try {
        localVideoTrack.play(localEl, { fit: 'cover', mirror: facingMode === 'user' });
      } catch (_) {}
      applyLayout();
    },

    renewToken: async function (args) {
      if (!client) throw new Error('engine');
      await client.renewToken(String(args.token || ''));
    }
  };

  window.__hostRtc = {
    invoke: function (reqId, method, args) {
      var fn = handlers[method];
      if (typeof fn !== 'function') {
        sendResult(reqId, false, -2, 'unknown_method');
        return true;
      }
      enqueue(reqId, function () { return fn(args || {}); });
      return true;
    },
    syncLayout: function (next) {
      if (!next || typeof next !== 'object') return;
      layoutState = {
        mode: String(next.mode || 'parked'),
        remoteUid: Number(next.remoteUid || 0) >>> 0,
        leftPct: Number(next.leftPct || 0),
        topPct: Number(next.topPct || 0),
        widthPct: Number(next.widthPct || 100),
        heightPct: Number(next.heightPct || 100)
      };
      applyLayout();
    },
    dispose: function () {
      disposing = true;
      epoch += 1;
      teardownClient();
    }
  };

  try { bridge && bridge.onPageReady(); } catch (_) {}
})();
</script>
</body>
</html>"""
}
