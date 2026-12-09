package io.lynativekit.media

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost

/**
 * Launches the system album, document picker and camera on the main thread through [HostPlugins.launchForResult],
 * one at a time (a new launch cancels the pending one). Some pickers return without a result: once the page is back in
 * front with window focus, a still-pending launch is reported as a cancel instead of hanging.
 */
internal object MediaPickers : HostListener {
    private var visual: ((List<Uri>) -> Unit)? = null
    private var documents: ((List<Uri>) -> Unit)? = null
    private var camera: ((Boolean) -> Unit)? = null
    private var generation = 0
    private var leftForeground = false
    private var launchedAt = 0L
    private val watchdog = Runnable {
        val activity = HostPlugins.activity()
        if (HostPlugins.isResumed() && activity?.hasWindowFocus() == true && pending()) cancelAll()
    }

    /** [mode]: "image", "video" or anything else for both. [maxCount] above 1 allows several items. */
    fun launchVisual(mode: String, maxCount: Int, callback: (List<Uri>) -> Unit) = HostPlugins.runOnMain {
        val multiple = maxCount > 1
        val token = begin()
        visual = callback
        val type = when (mode) {
            "image" -> ActivityResultContracts.PickVisualMedia.ImageOnly
            "video" -> ActivityResultContracts.PickVisualMedia.VideoOnly
            else -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }
        val request = PickVisualMediaRequest(type)
        val fallback = {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                this.type = when (mode) { "image" -> "image/*"; "video" -> "video/*"; else -> "*/*" }
                if (mode != "image" && mode != "video") putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            launchContent(token, intent) { deliverVisual(token, it) }
        }
        if (multiple) {
            HostPlugins.launchForResult(ActivityResultContracts.PickMultipleVisualMedia(maxCount), request, fallback) { deliverVisual(token, it) }
        } else {
            HostPlugins.launchForResult(ActivityResultContracts.PickVisualMedia(), request, fallback) { deliverVisual(token, listOfNotNull(it)) }
        }
    }

    fun launchDocuments(multiple: Boolean, mimeTypes: Array<String>, callback: (List<Uri>) -> Unit) = HostPlugins.runOnMain {
        val token = begin()
        documents = callback
        val types = if (mimeTypes.isEmpty()) arrayOf("*/*") else mimeTypes
        val fallback = {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = if (types.size == 1) types[0] else "*/*"
                if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types)
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            launchContent(token, intent) { deliverDocuments(token, it) }
        }
        if (multiple) {
            HostPlugins.launchForResult(ActivityResultContracts.OpenMultipleDocuments(), types, fallback) { deliverDocuments(token, it) }
        } else {
            HostPlugins.launchForResult(ActivityResultContracts.OpenDocument(), types, fallback) { deliverDocuments(token, listOfNotNull(it)) }
        }
    }

    /**
     * Writes the photo or video to [outputUri]; replies whether the camera saved one. [maxSeconds] above 0 asks the
     * camera app to stop recording at that length.
     */
    fun launchCamera(video: Boolean, maxSeconds: Int, outputUri: Uri, callback: (Boolean) -> Unit) = HostPlugins.runOnMain {
        val token = begin()
        camera = callback
        val unavailable = { deliverCamera(token, false) }
        if (video) {
            val contract = object : ActivityResultContracts.CaptureVideo() {
                override fun createIntent(context: Context, input: Uri): Intent =
                    super.createIntent(context, input).apply {
                        if (maxSeconds > 0) putExtra(MediaStore.EXTRA_DURATION_LIMIT, maxSeconds)
                    }
            }
            HostPlugins.launchForResult(contract, outputUri, unavailable) { deliverCamera(token, it) }
        } else {
            HostPlugins.launchForResult(ActivityResultContracts.TakePicture(), outputUri, unavailable) { deliverCamera(token, it) }
        }
    }

    private fun launchContent(token: Int, intent: Intent, deliver: (List<Uri>) -> Unit) {
        HostPlugins.launchForResult(ActivityResultContracts.StartActivityForResult(), intent, { deliver(emptyList()) }) { res ->
            if (res.resultCode != Activity.RESULT_OK) {
                deliver(emptyList())
                return@launchForResult
            }
            val out = mutableListOf<Uri>()
            val clip = res.data?.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { out.add(it) }
            } else {
                res.data?.data?.let { out.add(it) }
            }
            if (token == generation) deliver(out)
        }
    }

    private fun begin(): Int {
        cancelAll()
        leftForeground = false
        launchedAt = SystemClock.uptimeMillis()
        return ++generation
    }

    private fun pending() = visual != null || documents != null || camera != null

    private fun cancelAll() {
        HostPlugins.cancelOnMain(watchdog)
        visual?.invoke(emptyList()); visual = null
        documents?.invoke(emptyList()); documents = null
        camera?.invoke(false); camera = null
        leftForeground = false
    }

    private fun deliverVisual(token: Int, uris: List<Uri>) {
        if (token != generation) return
        HostPlugins.cancelOnMain(watchdog)
        val cb = visual ?: return
        visual = null
        cb(uris)
    }

    private fun deliverDocuments(token: Int, uris: List<Uri>) {
        if (token != generation) return
        HostPlugins.cancelOnMain(watchdog)
        val cb = documents ?: return
        documents = null
        cb(uris)
    }

    private fun deliverCamera(token: Int, ok: Boolean) {
        if (token != generation) return
        HostPlugins.cancelOnMain(watchdog)
        val cb = camera ?: return
        camera = null
        cb(ok)
    }

    override fun onPaused(host: PluginHost) {
        if (pending()) leftForeground = true
        HostPlugins.cancelOnMain(watchdog)
    }

    override fun onResumed(host: PluginHost) {
        if (!pending()) return
        if (leftForeground || SystemClock.uptimeMillis() - launchedAt > 3_000L) {
            HostPlugins.cancelOnMain(watchdog)
            HostPlugins.postOnMain(900L, watchdog)
        }
    }

    override fun onDestroyed(host: PluginHost, finishing: Boolean) {
        cancelAll()
    }
}
