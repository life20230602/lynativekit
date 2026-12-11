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

    /**
     * Default longest system-camera video in seconds when `captureCamera` is called without `maxSeconds`
     * (sent as EXTRA_DURATION_LIMIT; one more second is accepted on check). 0: no limit.
     */
    @JvmStatic
    var maxCameraVideoSeconds: Int = 0

    /**
     * Largest file the plugin returns, saves or shares, in bytes. Picked files that are still larger after
     * processing are reported with `overLimit: "unread"`; the unscaled image original is kept only up to this size.
     */
    @JvmStatic
    var maxFileBytes: Long = 20L * 1024L * 1024L

    /** Picked files of this size or larger are rejected before copying with `overLimit: "limit"`. */
    @JvmStatic
    var maxSourceBytes: Long = 500L * 1024L * 1024L

    /** Picked images larger than this are not decoded and are reported with `overLimit: "unread"`. */
    @JvmStatic
    var maxImageSourceBytes: Long = 80L * 1024L * 1024L

    /** Most items one album or document pick returns (the `maxCount` argument is capped to this). */
    @JvmStatic
    var maxPickCount: Int = 9

    /** Processed images are scaled down to this long edge (pixels). */
    @JvmStatic
    var imageMaxLongEdge: Int = 1920

    /**
     * Long images (long edge more than 2.6 times the short edge, such as long screenshots) are scaled to fit
     * [longImageMaxShortEdge] by [longImageMaxLongEdge] instead, so text stays readable.
     */
    @JvmStatic
    var longImageMaxShortEdge: Int = 1280

    @JvmStatic
    var longImageMaxLongEdge: Int = 4096

    /** JPEG quality (0 to 100) of re-encoded images. */
    @JvmStatic
    var imageJpegQuality: Int = 80

    /** JPEG, PNG and WebP images up to this size that need no rotation or scaling are returned unchanged. */
    @JvmStatic
    var imagePassthroughBytes: Long = 260L * 1024L

    /** Transcoded videos are scaled down to this long edge (pixels; 1280 is 720p). */
    @JvmStatic
    var videoMaxLongEdge: Int = 1280

    /** Highest video bit rate of a transcode, in bits per second. */
    @JvmStatic
    var videoMaxBitrate: Int = 2_000_000

    /** The transcode lowers the bit rate with the duration so the output stays near this size, in bytes. */
    @JvmStatic
    var videoTargetBytes: Long = 18L * 1024L * 1024L

    /** MP4 videos up to this size are returned without transcoding. */
    @JvmStatic
    var videoPassthroughBytes: Long = 3L * 1024L * 1024L

    /** A transcode that has not finished after this many milliseconds is abandoned (the original is used). */
    @JvmStatic
    var videoTranscodeTimeoutMs: Long = 45_000L

    /** Directory under cacheDir that `writeImageFile` writes to (`clearImageFiles` removes it). */
    @JvmStatic
    var imageFileDirectory: String = "lynativekit-images"

    /** Largest picture `writeImageFile` accepts, in bytes. */
    @JvmStatic
    var maxImageFileBytes: Int = 2 * 1024 * 1024

    /** Most files `writeImageFile` keeps; the oldest are removed beyond this. */
    @JvmStatic
    var maxImageFiles: Int = 300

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
