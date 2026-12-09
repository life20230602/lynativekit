package io.lynativekit.media

import android.content.Context
import androidx.core.content.FileProvider
import io.lynativekit.core.HostPlugins

/** The plugin's own FileProvider (authority `<applicationId>.lynativekit.media`, see the library manifest). */
class MediaFileProvider : FileProvider()

/**
 * Album, camera, documents, saving and sharing pictures and text, and opening downloaded files with other apps
 * (module `HostMedia`). Only what the user picked or the page already holds is processed; nothing is uploaded.
 */
object MediaPlugin {
    /** FileProvider authority; null uses the plugin's own provider (`<packageName>.lynativekit.media`). */
    @JvmStatic
    var fileProviderAuthority: String? = null

    /** Longest system-camera video in seconds (EXTRA_DURATION_LIMIT; one more second is accepted on check). */
    @JvmStatic
    var maxCameraVideoSeconds: Int = MediaModule.MAX_CAMERA_VIDEO_SECONDS

    private var installed = false

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("media", MediaModule::class.java)
        HostPlugins.addListener(MediaPickers)
    }

    internal fun authority(context: Context): String = fileProviderAuthority ?: "${context.packageName}.lynativekit.media"
}
