package io.lynativekit.media

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.Surface
import android.webkit.MimeTypeMap
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyArray
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Media and file module (default module name `HostMedia`):
 * 1. saveImage / shareImage: save an image the page holds to the gallery, or hand it to the share sheet; shareText:
 *    write text the page holds to a .txt and hand it to the share sheet.
 * 2. openFile: hand a file in the app's private directories to another app (".b64" files are decoded first).
 * 3. pickVisualMedia: system photo picker; images are EXIF-oriented and compressed (the unscaled original is kept
 *    for callers that need it) with a small cover; videos get a first-frame cover, duration and a hardware H.264 MP4
 *    transcode. selectVisualMedia + prepareVisualMedia split the same work into two steps.
 * 4. pickDocuments: system document picker; empty and oversized files are rejected before copying, the rest are
 *    streamed into the private directory.
 * 5. captureCamera: system camera photo or video (optional length limit), then the same processing.
 * Limits and quality settings come from [MediaPlugin]. System screens are launched through [MediaPickers]
 * (core's HostPlugins.launchForResult); files leave the app only through the plugin's FileProvider.
 */
class MediaModule(context: Context) : LynxModule(context) {
    @LynxMethod
    fun saveImage(base64: String?, mime: String?, callback: Callback?) {
        val type = when (mime) { "image/jpeg", "image/png", "image/gif", "image/webp", "image/heic", "image/heif" -> mime else -> null }
        if (type == null || base64.isNullOrEmpty()) { callback?.invoke(-1); return }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && !legacyWriteGranted()) { callback?.invoke(-2); return }
        ioExecutor.execute {
            val bytes = validateAndNormalizeBase64Payload(base64, maxBytes())?.let { decodeValidatedBase64(it, maxBytes()) }
            if (bytes == null) {
                mainHandler.post { callback?.invoke(-1) }
                return@execute
            }
            val ext = type.substringAfter('/').replace("jpeg", "jpg")
            val name = "image_${System.currentTimeMillis()}.$ext"
            val code = if (write(bytes, type, name)) 0 else -1
            mainHandler.post { callback?.invoke(code) }
        }
    }

    @LynxMethod
    fun shareImage(base64: String?, mime: String?, callback: Callback?) {
        val type = when (mime) { "image/jpeg", "image/png" -> mime else -> null }
        val normalized = if (type != null) validateAndNormalizeBase64Payload(base64, maxBytes()) else null
        val activity = HostPlugins.activity()
        if (type == null || normalized == null || activity == null || activity.isFinishing || activity.isDestroyed) {
            callback?.invoke(-1)
            return
        }
        ioExecutor.execute {
            try {
                val bytes = decodeValidatedBase64(normalized, maxBytes())
                if (bytes == null) {
                    mainHandler.post { callback?.invoke(-1) }
                    return@execute
                }
                val now = System.currentTimeMillis()
                val staleBefore = now - SHARE_TEMP_RETENTION_MS
                val directory = File(mContext.cacheDir, "share").apply {
                    mkdirs()
                    listFiles()?.forEach { old ->
                        if (old.name.endsWith(".tmp") || old.lastModified() < staleBefore) {
                            old.delete()
                        }
                    }
                }
                val ext = type.substringAfter('/').replace("jpeg", "jpg")
                val file = File(directory, "image_${now}_${UUID.randomUUID().toString().take(8)}.$ext")
                val tmp = File(directory, "${file.name}.tmp")
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                if (!tmp.renameTo(file)) {
                    FileOutputStream(file).use { out ->
                        out.write(bytes)
                        out.fd.sync()
                    }
                    tmp.delete()
                }
                val uri = FileProvider.getUriForFile(mContext, MediaPlugin.authority(mContext), file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    setType(type)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) {
                        callback?.invoke(-1)
                        return@runOnUiThread
                    }
                    try {
                        activity.startActivity(Intent.createChooser(send, null))
                        callback?.invoke(0)
                    } catch (_: Exception) {
                        callback?.invoke(-1)
                    }
                }
            } catch (_: Throwable) {
                mainHandler.post { callback?.invoke(-1) }
            }
        }
    }

    /**
     * Writes the text the page already holds (for example a log) to one UTF-8 file under cache/share and hands it
     * to the system share sheet. [name] must match `[A-Za-z0-9._-]{1,80}.txt`. Results: 0 sheet opened, -1 failed.
     * Android does not report what the user picked.
     */
    @LynxMethod
    fun shareText(name: String?, text: String?, callback: Callback?) {
        val safe = name?.takeIf { TEXT_NAME.matches(it) }
        val activity = HostPlugins.activity()
        if (safe == null || text.isNullOrEmpty() || text.length > MAX_TEXT_CHARS || activity == null) { callback?.invoke(-1); return }
        try {
            val directory = File(mContext.cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val file = File(directory, safe)
            file.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(mContext, MediaPlugin.authority(mContext), file)
            val send = Intent(Intent.ACTION_SEND).apply {
                setType("text/plain"); putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, safe)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.runOnUiThread {
                try { activity.startActivity(Intent.createChooser(send, null)); callback?.invoke(0) }
                catch (_: Exception) { callback?.invoke(-1) }
            }
        } catch (_: Exception) { callback?.invoke(-1) }
    }

    /**
     * Opens a file the app already has with another app. Only an existing file inside this app's filesDir or cacheDir
     * (after resolving symlinks) is accepted, anything else answers "bad-path". JS cannot write binary files, so a
     * name ending in ".b64" holds the file as Base64 text and is decoded into cache/open first; a binary file
     * outside cacheDir is copied there. The file goes out through the plugin FileProvider as ACTION_VIEW with a read
     * grant, inside the system chooser. Results: "ok" chooser opened, "no-app" nothing can view this type, "fail".
     * Nothing is uploaded and nothing leaves the app except through the app the user picks.
     * The copy is named after the file's display name, made safe with the OPEN_NAME rule, inside a fresh
     * cache/open/<random>/ directory; every earlier copy there is removed first, so at most one plain copy remains.
     */
    @LynxMethod
    fun openFile(path: String?, mime: String?, name: String?, callback: Callback?) {
        val source = privateOpenSource(path)
        if (source == null) { callback?.invoke("bad-path"); return }
        val type = mime?.trim()?.lowercase()?.takeIf { OPEN_MIME.matches(it) } ?: "application/octet-stream"
        ioExecutor.execute {
            val target = try { prepareOpenFile(source, name) } catch (_: Exception) { null }
            mainHandler.post {
                val activity = HostPlugins.activity()
                if (target == null || activity == null) { callback?.invoke("fail"); return@post }
                try {
                    val uri = FileProvider.getUriForFile(mContext, MediaPlugin.authority(mContext), target)
                    val view = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, type); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    if (mContext.packageManager.queryIntentActivities(view, 0).isEmpty()) { callback?.invoke("no-app"); return@post }
                    activity.startActivity(Intent.createChooser(view, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    callback?.invoke("ok")
                } catch (_: android.content.ActivityNotFoundException) {
                    callback?.invoke("no-app")
                } catch (_: Exception) {
                    callback?.invoke("fail")
                }
            }
        }
    }

    /**
     * The file's display name made safe with the OPEN_NAME rule: other characters become "_", the stored
     * copy's extension is kept so the viewer sees the right type; a name with nothing left falls back to the stored one.
     */
    private fun safeOpenName(displayName: String?, stored: String): String {
        val ext = stored.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length <= 12 }?.let { ".$it" } ?: ""
        val raw = displayName?.trim()?.take(200).orEmpty()
        val base = (if (ext.isNotEmpty() && raw.lowercase().endsWith(ext.lowercase())) raw.dropLast(ext.length) else raw)
            .replace(Regex("[^A-Za-z0-9._-]"), "_").replace(Regex("_+"), "_").trim('_', '.', '-')
            .take(120 - ext.length)
        val candidate = base + ext
        return if (base.any { it.isLetterOrDigit() } && OPEN_NAME.matches(candidate)) candidate else stored
    }

    /** An existing regular file under filesDir or cacheDir, judged after resolving symlinks. */
    private fun privateOpenSource(path: String?): File? {
        val raw = path?.removePrefix("file://")?.takeIf { it.startsWith("/") && it.length <= 4096 && !it.contains('\u0000') } ?: return null
        return try {
            val file = File(raw).canonicalFile
            val roots = listOf(mContext.filesDir.canonicalFile, mContext.cacheDir.canonicalFile)
            if (roots.none { file.path.startsWith(it.path + File.separator) }) return null
            if (!file.isFile || file.length() <= 0L || file.length() > MAX_OPEN_SOURCE_BYTES) return null
            file
        } catch (_: Exception) { null }
    }

    /** The file handed to the viewer: Base64 copies are decoded, other files copied, into cache/open/<random>/<safe name>. */
    private fun prepareOpenFile(source: File, displayName: String?): File? {
        val cache = mContext.cacheDir.canonicalFile
        val encoded = source.name.endsWith(".b64")
        val stored = (if (encoded) source.name.removeSuffix(".b64") else source.name).takeIf { OPEN_NAME.matches(it) } ?: return null
        val name = safeOpenName(displayName, stored)
        val root = File(cache, "open").apply { mkdirs() }
        if (source.path.startsWith(root.canonicalPath + File.separator)) return null
        // Keep only this one decoded copy: every copy handed out before is deleted.
        root.listFiles()?.forEach { it.deleteRecursively() }
        val directory = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(directory, name)
        val part = File(directory, "$name.part")
        try {
            java.io.FileInputStream(source).use { raw ->
                val input = if (encoded) android.util.Base64InputStream(raw, Base64.DEFAULT) else raw
                FileOutputStream(part).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_OPEN_SOURCE_BYTES) throw IllegalStateException("too large")
                        out.write(buffer, 0, read)
                    }
                    if (total <= 0L) throw IllegalStateException("empty")
                }
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IllegalStateException("rename")
            return target
        } catch (error: Exception) {
            directory.deleteRecursively()
            throw error
        }
    }

    /**
     * Writes one picture the page already holds (for example an avatar it downloaded and decoded) into
     * cache/<[MediaPlugin.imageFileDirectory]> so `<image>` can show it from a file:// address. JS cannot write binary
     * files, and a base64 data: address is decoded again by every `<image>` that shows it. Only the bytes passed in are
     * written; nothing is downloaded or uploaded. [name] is "<key>-<version>.<jpg|jpeg|png|gif|webp>" (key and version
     * `[A-Za-z0-9_]{1,64}`); writing removes other files of the same key. The bytes must start with that picture
     * type's signature and be at most [MediaPlugin.maxImageFileBytes]. At most [MediaPlugin.maxImageFiles] files are
     * kept (oldest removed). A file of the same name and size is reused. Answers the file:// address, or "" on failure.
     */
    @LynxMethod
    fun writeImageFile(name: String?, base64: String?, callback: Callback?) {
        val match = name?.let { IMAGE_FILE_NAME.matchEntire(it) }
        val limit = MediaPlugin.maxImageFileBytes.coerceIn(1, Int.MAX_VALUE / 2)
        if (match == null || base64.isNullOrEmpty() || base64.length > limit.toLong() * 4 / 3 + 8) { callback?.invoke(""); return }
        imageFileExecutor.execute {
            val answer = try {
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (bytes.isEmpty() || bytes.size > limit || !imageSignatureMatches(bytes, match.groupValues[3])) ""
                else {
                    val directory = imageFileDirectory().apply { mkdirs() }
                    val target = File(directory, name!!)
                    if (!(target.isFile && target.length() == bytes.size.toLong())) {
                        val part = File(directory, "$name.part")
                        FileOutputStream(part).use { it.write(bytes); it.fd.sync() }
                        if (!part.renameTo(target)) { part.delete(); throw IOException("rename") }
                    }
                    val prefix = "${match.groupValues[1]}-"
                    val files = directory.listFiles()?.filter { it.isFile } ?: emptyList()
                    files.filter { it.name.startsWith(prefix) && it.name != name }.forEach { it.delete() }
                    val kept = files.filter { it.exists() && !it.name.endsWith(".part") }
                    val most = MediaPlugin.maxImageFiles.coerceAtLeast(1)
                    if (kept.size > most) {
                        kept.filter { it.name != name }.sortedBy { it.lastModified() }.take(kept.size - most).forEach { it.delete() }
                    }
                    Uri.fromFile(target).toString()
                }
            } catch (_: Exception) { "" }
            callback?.invoke(answer)
        }
    }

    /** Removes every file [writeImageFile] wrote (for example on logout). Results: 0 removed, -1 failed. */
    @LynxMethod
    fun clearImageFiles(callback: Callback?) {
        imageFileExecutor.execute {
            val ok = try { imageFileDirectory().let { !it.exists() || it.deleteRecursively() } } catch (_: Exception) { false }
            callback?.invoke(if (ok) 0 else -1)
        }
    }

    private fun imageFileDirectory(): File = File(mContext.cacheDir, MediaPlugin.imageFileDirectory)

    private fun imageSignatureMatches(bytes: ByteArray, extension: String): Boolean {
        fun at(index: Int, value: Int) = bytes.size > index && (bytes[index].toInt() and 0xff) == value
        return when (extension) {
            "jpg", "jpeg" -> at(0, 0xff) && at(1, 0xd8) && at(2, 0xff)
            "png" -> at(0, 0x89) && at(1, 0x50) && at(2, 0x4e) && at(3, 0x47)
            "gif" -> at(0, 0x47) && at(1, 0x49) && at(2, 0x46)
            "webp" -> at(0, 0x52) && at(1, 0x49) && at(2, 0x46) && at(3, 0x46) && at(8, 0x57) && at(9, 0x45) && at(10, 0x42) && at(11, 0x50)
            else -> false
        }
    }

    @LynxMethod
    fun pickVisualMedia(mediaMode: String?, maxCount: Int, callback: Callback?) {
        pickVisual(mediaMode, maxCount, callback, deferred = mediaMode == "album-selection")
    }

    /**
     * Two-step picking, step 1: as soon as the system picker returns, answer metadata and a selectionId only, without
     * copying or decoding; step 2, prepareVisualMedia, processes one item by id. Same as pickVisualMedia's
     * "album-selection" mode.
     */
    @LynxMethod
    fun selectVisualMedia(mediaMode: String?, maxCount: Int, callback: Callback?) {
        pickVisual(mediaMode, maxCount, callback, deferred = true)
    }

    private fun pickVisual(mediaMode: String?, maxCount: Int, callback: Callback?, deferred: Boolean) {
        val activity = HostPlugins.activity()
        if (activity == null) {
            invokeCancelled(callback)
            return
        }
        val mode = when (mediaMode?.lowercase()) {
            "image" -> "image"
            "video" -> "video"
            else -> "all"
        }
        val limit = maxCount.coerceIn(1, MediaPlugin.maxPickCount.coerceAtLeast(1))
        MediaPickers.launchVisual(mode, limit) { uris ->
            if (uris.isEmpty()) {
                mainHandler.post { invokeCancelled(callback) }
                return@launchVisual
            }
            // A previous transcode cannot delay the next selection's metadata.
            (if (deferred) selectionExecutor else ioExecutor).execute {
                val assets = JavaOnlyArray()
                val dir = if (deferred) null else preparePickedDir()
                for (uri in uris.take(limit)) {
                    try {
                        val meta = queryUriMeta(mContext.contentResolver, uri, deferred)
                        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(meta.rawMime).orEmpty().lowercase()
                            .ifEmpty { meta.displayName.substringAfterLast('.', "").lowercase() }
                            .takeIf { it.matches(Regex("[a-z0-9]{1,12}")) } ?: if (mode == "video") "mp4" else "jpg"
                        val mime = resolveMediaMime(meta.rawMime, ext, mode == "video")
                        val pick = AlbumPick(uri, meta.displayName.ifBlank { "media_${System.currentTimeMillis()}.$ext" }, mime, ext, meta.reportedSize, meta.coverSize)
                        val rejected = when {
                            pick.size >= MediaPlugin.maxSourceBytes -> "limit"
                            pick.size == 0L -> "empty"
                            !pick.video && pick.size > MediaPlugin.maxImageSourceBytes -> "unread"
                            else -> null
                        }
                        val asset = when {
                            rejected != null -> overLimitAsset(pick.name, pick.mime, pick.size, rejected)
                            deferred -> selectedAlbumAsset(pick)
                            else -> prepareAlbumAsset(pick, dir!!)
                        }
                        if (asset != null) assets.pushMap(asset)
                    } catch (_: Exception) {
                        // Skip a bad provider result without losing the remaining selections.
                    }
                }
                mainHandler.post { callback?.invoke(JavaOnlyMap().apply { putBoolean("cancelled", false); putArray("assets", assets) }) }
            }
        }
    }

    private class AlbumPick(val uri: Uri, val name: String, val mime: String, val ext: String, val size: Long, val coverSize: android.util.Size?) {
        val video get() = mime.startsWith("video/")
    }
    private val albumSelections = LinkedHashMap<String, AlbumPick>(16, 0.75f, true)
    // Keep only a bounded number of encoded bytes. The key is this specific grant, even
    // when two successive selections have the same file name and provider URI.
    private val albumVideoCovers = object : android.util.LruCache<AlbumPick, String>(4 * 1024 * 1024) {
        override fun sizeOf(key: AlbumPick, value: String) = value.length * 2
    }

    private fun selectedAlbumAsset(pick: AlbumPick): JavaOnlyMap {
        val id = UUID.randomUUID().toString()
        synchronized(albumSelections) {
            if (albumSelections.size >= 256) albumSelections.remove(albumSelections.keys.first())
            albumSelections[id] = pick
        }
        return JavaOnlyMap().apply {
            putString("selectionId", id); putString("uri", pick.uri.toString())
            putString("name", pick.name); putString("mimeType", pick.mime)
            if (pick.size >= 0) putDouble("size", pick.size.toDouble())
            pick.coverSize?.let {
                putInt("coverWidth", it.width); putInt("coverHeight", it.height)
                putInt("width", it.width); putInt("height", it.height)
            }
        }
    }

    /** Only operate on a URI returned by this instance's system photo picker. No path is accepted from JS. */
    @LynxMethod
    fun prepareVisualMedia(selectionId: String?, preview: Boolean, callback: Callback?) {
        val pick = synchronized(albumSelections) { albumSelections[selectionId] }
        if (pick == null) { callback?.invoke(JavaOnlyMap().apply { putString("error", "selection-expired") }); return }
        (if (preview) thumbnailExecutor else ioExecutor).execute {
            val data = try {
                if (preview) albumThumbnail(pick) else prepareAlbumAsset(pick, preparePickedDir(), reuseCover = true)
            } catch (_: Exception) { null }
            mainHandler.post { callback?.invoke(data ?: JavaOnlyMap().apply { putString("error", "unread") }) }
        }
    }

    private fun prepareAlbumAsset(pick: AlbumPick, dir: File, reuseCover: Boolean = false): JavaOnlyMap? {
        val rawFile = File(dir, "raw_${UUID.randomUUID()}.${pick.ext}")
        val maxCopy = if (pick.video) MediaPlugin.maxSourceBytes - 1L else MediaPlugin.maxImageSourceBytes
        val copied = try {
            copyStreamBounded(mContext.contentResolver.openInputStream(pick.uri), rawFile, maxCopy)
        } catch (_: Exception) {
            // A disconnected or revoked provider can fail after it has already supplied part of the file.
            rawFile.delete()
            return null
        }
        if (copied <= 0L) {
            rawFile.delete()
            if (copied == COPY_STREAM_MISSING) return null
            val reason = if (copied == 0L) "empty" else if (pick.video) "limit" else "unread"
            return overLimitAsset(pick.name, pick.mime, if (copied == 0L) 0L else maxCopy + 1L, reason)
        }
        val prepared = try {
            if (pick.video) preparePickedVideo(rawFile, dir, pick.name, pick.mime, maxSeconds = 0, albumPick = if (reuseCover) pick else null)
            else preparePickedImage(rawFile, dir, pick.name, pick.mime, keepOrigin = true)
        } catch (_: Exception) { null }
        if (prepared == null) rawFile.delete()
        else if (!pick.video && copied <= maxBytes() && rawFile.exists() && !prepared.hasKey("originUri") && !prepared.hasKey("overLimit")) {
            // GIF and image pass-through retain these exact bytes. Original sends can reuse
            // our copy even if the provider's temporary grant has expired since preparation.
            prepared.putString("originUri", Uri.fromFile(rawFile).toString())
            prepared.putDouble("originSize", copied.toDouble())
        }
        return prepared
    }

    private fun albumThumbnail(pick: AlbumPick): JavaOnlyMap {
        val result = JavaOnlyMap()
        val resolver = mContext.contentResolver
        if (pick.video) {
            val retriever = MediaMetadataRetriever()
            var millis = 0L
            var cover: String? = null
            try {
                retriever.setDataSource(mContext, pick.uri)
                millis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                cover = albumVideoCover(pick, retriever)
            } catch (_: Exception) { } finally { try { retriever.release() } catch (_: Exception) { } }
            if (millis <= 0L) millis = try {
                resolver.query(pick.uri, arrayOf(MediaStore.Video.VideoColumns.DURATION), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
                } ?: 0L
            } catch (_: Exception) { 0L }
            if (millis > 0L) result.putDouble("seconds", max(1, (millis / 1000.0).roundToInt()).toDouble())
            if (cover != null) { result.putString("coverBase64", cover); return result }
        }
        val bitmap = if (Build.VERSION.SDK_INT >= 29) try {
            resolver.loadThumbnail(pick.uri, android.util.Size(320, 320), null)
        } catch (_: Exception) { null } else null
        bitmap?.let { frame ->
            try { bitmapToSmallCoverBase64(frame, 256, 72)?.let { result.putString("coverBase64", it) } }
            finally { frame.recycle() }
        }
        return result
    }

    @LynxMethod
    fun pickDocuments(multiple: Boolean, callback: Callback?) {
        val activity = HostPlugins.activity()
        if (activity == null) {
            invokeCancelled(callback)
            return
        }
        MediaPickers.launchDocuments(multiple, arrayOf("*/*")) { uris ->
            if (uris.isEmpty()) {
                mainHandler.post { invokeCancelled(callback) }
                return@launchDocuments
            }
            ioExecutor.execute {
                val assets = JavaOnlyArray()
                val dir = preparePickedDir()
                val resolver = mContext.contentResolver
                val cap = if (multiple) MediaPlugin.maxPickCount.coerceAtLeast(1) else 1
                for (uri in uris.take(cap)) {
                    try {
                        val meta = queryUriMeta(resolver, uri)
                        val resolvedName = meta.displayName.ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "file" }
                        val mime = meta.rawMime.ifBlank { "application/octet-stream" }

                        if (meta.reportedSize >= MediaPlugin.maxSourceBytes) {
                            assets.pushMap(overLimitAsset(resolvedName, mime, meta.reportedSize, "limit"))
                            continue
                        }
                        if (meta.reportedSize > maxBytes()) {
                            assets.pushMap(overLimitAsset(resolvedName, mime, meta.reportedSize, "unread"))
                            continue
                        }
                        if (meta.reportedSize == 0L) {
                            assets.pushMap(overLimitAsset(resolvedName, mime, 0L, "empty"))
                            continue
                        }

                        val ext = resolvedName.substringAfterLast('.', "").lowercase()
                            .filter { it in 'a'..'z' || it in '0'..'9' }.take(10)
                        val suffix = if (ext.isNotEmpty()) ".$ext" else ".bin"
                        val outFile = File(dir, "doc_${UUID.randomUUID()}$suffix")
                        val copied = copyStreamBounded(resolver.openInputStream(uri), outFile, maxBytes())
                        if (copied == COPY_STREAM_MISSING) {
                            outFile.delete()
                            continue
                        }
                        if (copied == 0L) {
                            outFile.delete()
                            assets.pushMap(overLimitAsset(resolvedName, mime, 0L, "empty"))
                            continue
                        }
                        if (copied == COPY_EXCEEDED) {
                            outFile.delete()
                            val sizeReport = if (meta.reportedSize > maxBytes()) meta.reportedSize else maxBytes() + 1L
                            assets.pushMap(overLimitAsset(resolvedName, mime, sizeReport, "unread"))
                            continue
                        }

                        assets.pushMap(JavaOnlyMap().apply {
                            putString("uri", Uri.fromFile(outFile).toString())
                            putString("path", outFile.absolutePath)
                            putString("name", resolvedName)
                            putString("mimeType", mime)
                            putDouble("size", copied.toDouble())
                        })
                    } catch (_: Exception) {
                        // Skip one unreadable document instead of losing the whole result.
                    }
                }
                mainHandler.post {
                    callback?.invoke(JavaOnlyMap().apply {
                        putBoolean("cancelled", false)
                        putArray("assets", assets)
                    })
                }
            }
        }
    }

    /** [maxSeconds]: longest video; below 0 uses [MediaPlugin.maxCameraVideoSeconds], 0 means no limit. */
    @LynxMethod
    fun captureCamera(mode: String?, maxSeconds: Int, callback: Callback?) {
        val videoLimit = if (maxSeconds < 0) MediaPlugin.maxCameraVideoSeconds else maxSeconds
        val activity = HostPlugins.activity()
        if (activity == null) {
            invokeCancelled(callback)
            return
        }
        val isVideo = mode?.lowercase() == "video"
        val proceed = {
            val ext = if (isVideo) "mp4" else "jpg"
            val captureFile = File(mContext.cacheDir, "lynativekit-camera-${System.currentTimeMillis()}.$ext")
            val authority = MediaPlugin.authority(mContext)
            val outputUri = try {
                FileProvider.getUriForFile(mContext, authority, captureFile)
            } catch (_: Exception) {
                null
            }
            if (outputUri == null) {
                captureFile.delete()
                mainHandler.post {
                    callback?.invoke(JavaOnlyMap().apply {
                        putBoolean("cancelled", false)
                        putString("error", "camera_unavailable")
                        putArray("assets", JavaOnlyArray())
                    })
                }
            } else {
                MediaPickers.launchCamera(isVideo, videoLimit, outputUri) { ok ->
                    if (!ok || !captureFile.exists() || captureFile.length() <= 0L) {
                        captureFile.delete()
                        mainHandler.post { invokeCancelled(callback) }
                        return@launchCamera
                    }
                    ioExecutor.execute {
                        val dir = preparePickedDir()
                        val defaultName = "camera_${System.currentTimeMillis()}.$ext"
                        val prepared = try {
                            if (isVideo) {
                                preparePickedVideo(captureFile, dir, defaultName, "video/mp4", maxSeconds = videoLimit)
                            } else {
                                preparePickedImage(captureFile, dir, defaultName, "image/jpeg", keepOrigin = false)
                            }
                        } catch (_: Exception) {
                            null
                        } finally {
                            // The camera's raw capture in cacheDir is removed once the processed copy exists.
                            if (captureFile.exists() && captureFile.parentFile == mContext.cacheDir) {
                                captureFile.delete()
                            }
                        }
                        mainHandler.post {
                            if (prepared == null) {
                                callback?.invoke(JavaOnlyMap().apply {
                                    putBoolean("cancelled", false)
                                    putString("error", "prepare_failed")
                                    putArray("assets", JavaOnlyArray())
                                })
                            } else if (prepared.hasKey("tooLong") && prepared.getBoolean("tooLong")) {
                                callback?.invoke(JavaOnlyMap().apply {
                                    putBoolean("cancelled", false)
                                    putBoolean("tooLong", true)
                                    putArray("assets", JavaOnlyArray())
                                })
                            } else {
                                callback?.invoke(JavaOnlyMap().apply {
                                    putBoolean("cancelled", false)
                                    putArray("assets", JavaOnlyArray().apply { pushMap(prepared) })
                                })
                            }
                        }
                    }
                }
            }
        }

        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            proceed()
        } else {
            HostPlugins.requestPermission(Manifest.permission.CAMERA) { granted ->
                if (!granted) {
                    mainHandler.post {
                        callback?.invoke(JavaOnlyMap().apply {
                            putBoolean("cancelled", false)
                            putBoolean("permissionDenied", true)
                            putArray("assets", JavaOnlyArray())
                        })
                    }
                } else {
                    proceed()
                }
            }
        }
    }

    private data class UriMeta(val rawMime: String, val displayName: String, val reportedSize: Long, val coverSize: android.util.Size?)

    private fun queryUriMeta(resolver: android.content.ContentResolver, uri: Uri, album: Boolean = false): UriMeta {
        val rawType = try { resolver.getType(uri)?.trim().orEmpty() } catch (_: Exception) { "" }
        var displayName = ""
        var reportedSize = -1L
        var coverSize: android.util.Size? = null
        val basic = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val video = album && rawType.startsWith("video/")
        fun read(columns: Array<String>) {
            resolver.query(uri, columns, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx) ?: ""
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) reportedSize = c.getLong(sizeIdx)
                    if (video) {
                        fun number(name: String) = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }?.let { c.getInt(it) }
                        val w = number(MediaStore.MediaColumns.WIDTH) ?: return@use
                        val h = number(MediaStore.MediaColumns.HEIGHT) ?: return@use
                        val rotation = number(MediaStore.MediaColumns.ORIENTATION) ?: return@use
                        if (w in 1..99999 && h in 1..99999 && rotation % 90 == 0) {
                            coverSize = if (rotation % 180 == 0) jpegCoverSize(w, h) else jpegCoverSize(h, w)
                        }
                    }
                }
            }
        }
        try {
            read(if (video) basic + arrayOf(MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.ORIENTATION) else basic)
        } catch (_: Exception) {
            // Some document providers only implement OpenableColumns.
            if (video) try { read(basic) } catch (_: Exception) {}
        }
        return UriMeta(rawType, displayName, reportedSize, coverSize)
    }

    private fun resolveMediaMime(rawType: String, ext: String, preferVideo: Boolean): String = when {
        rawType.isNotEmpty() && rawType != "application/octet-stream" -> rawType
        ext == "png" -> "image/png"
        ext == "gif" -> "image/gif"
        ext == "webp" -> "image/webp"
        ext == "heic" || ext == "heif" -> "image/heic"
        ext == "mp4" || ext == "m4v" -> "video/mp4"
        ext == "mov" -> "video/quicktime"
        ext == "webm" -> "video/webm"
        ext == "3gp" -> "video/3gpp"
        preferVideo -> "video/mp4"
        else -> "image/jpeg"
    }

    private fun preparePickedDir(): File = File(mContext.filesDir, "picked").apply {
        mkdirs()
        val cutoff = System.currentTimeMillis() - 30 * 60 * 1000L
        listFiles()?.forEach { f -> if (f.lastModified() < cutoff) f.delete() }
    }

    private fun invokeCancelled(callback: Callback?) {
        callback?.invoke(JavaOnlyMap().apply {
            putBoolean("cancelled", true)
            putArray("assets", JavaOnlyArray())
        })
    }

    private fun overLimitAsset(name: String, mime: String, size: Long, reason: String): JavaOnlyMap =
        JavaOnlyMap().apply {
            putString("uri", "")
            putString("name", name)
            putString("mimeType", mime)
            putDouble("size", size.coerceAtLeast(0L).toDouble())
            putString("overLimit", reason)
        }

    private fun copyStreamBounded(input: java.io.InputStream?, target: File, maxBytes: Long): Long {
        val stream = input ?: return COPY_STREAM_MISSING
        var total = 0L
        var exceeded = false
        stream.use { src ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        exceeded = true
                        break
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        return if (exceeded) COPY_EXCEEDED else total
    }

    /**
     * Image processing (quality [MediaPlugin.imageJpegQuality], plus a small JPEG cover):
     * - GIFs keep the original file so the animation survives; only the cover comes from the first frame.
     * - Other images are EXIF-oriented and scaled to [MediaPlugin.imageMaxLongEdge]; long images (such as long
     *   screenshots) to [MediaPlugin.longImageMaxShortEdge] by [MediaPlugin.longImageMaxLongEdge] so text stays sharp.
     * - When re-encoding would not make an unrotated file smaller, the original is used instead.
     * - With [keepOrigin], an original up to [MediaPlugin.maxFileBytes] is returned as originUri.
     */
    private fun preparePickedImage(
        rawFile: File,
        dir: File,
        outName: String,
        resolvedMime: String,
        keepOrigin: Boolean,
    ): JavaOnlyMap? {
        val rawLength = rawFile.length()
        if (rawLength <= 0L) return null

        val lowerMime = resolvedMime.lowercase()
        if (lowerMime == "image/gif" || outName.endsWith(".gif", ignoreCase = true)) {
            if (rawLength > maxBytes()) {
                rawFile.delete()
                return overLimitAsset(outName, "image/gif", rawLength, "unread")
            }
            val gifFile = if (rawFile.parentFile == dir) rawFile else File(dir, "img_${UUID.randomUUID()}.gif").also { rawFile.copyTo(it, overwrite = true) }
            val coverB64 = decodeSmallCoverBase64(gifFile, Matrix())
            return JavaOnlyMap().apply {
                putString("uri", Uri.fromFile(gifFile).toString())
                putString("path", gifFile.absolutePath)
                putString("name", outName)
                putString("mimeType", "image/gif")
                putDouble("size", gifFile.length().toDouble())
                putDouble("originSize", rawLength.toDouble())
                if (coverB64 != null) putString("coverBase64", coverB64)
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(rawFile.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) {
            if (rawLength > maxBytes()) {
                rawFile.delete()
                return overLimitAsset(outName, resolvedMime, rawLength, "unread")
            }
            val target = if (rawFile.parentFile == dir) rawFile else File(dir, "img_${UUID.randomUUID()}.jpg").also { rawFile.copyTo(it, overwrite = true) }
            return JavaOnlyMap().apply {
                putString("uri", Uri.fromFile(target).toString())
                putString("path", target.absolutePath)
                putString("name", outName)
                putString("mimeType", resolvedMime)
                putDouble("size", target.length().toDouble())
            }
        }

        val exifMatrix = readExifMatrix(rawFile.absolutePath)
        val swapped = isSwappedExif(rawFile.absolutePath)
        val dispW = if (swapped) srcH else srcW
        val dispH = if (swapped) srcW else srcH
        val longSide = max(dispW, dispH)
        val shortSide = min(dispW, dispH).coerceAtLeast(1)
        val isLongStrip = longSide > shortSide * 2.6f
        val targetScale = if (isLongStrip) {
            min(1f, min(MediaPlugin.longImageMaxShortEdge.toFloat() / shortSide.toFloat(), MediaPlugin.longImageMaxLongEdge.toFloat() / longSide.toFloat()))
        } else {
            min(1f, MediaPlugin.imageMaxLongEdge.toFloat() / longSide.toFloat())
        }
        val outW = (dispW * targetScale).roundToInt().coerceAtLeast(1)
        val outH = (dispH * targetScale).roundToInt().coerceAtLeast(1)

        var sample = 1
        while ((srcW / (sample * 2)) >= max(outW, outH) && (srcH / (sample * 2)) >= min(outW, outH)) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(rawFile.absolutePath, decodeOpts)
        if (decoded == null) {
            if (rawLength > maxBytes()) {
                rawFile.delete()
                return overLimitAsset(outName, resolvedMime, rawLength, "unread")
            }
            val target = if (rawFile.parentFile == dir) rawFile else File(dir, "img_${UUID.randomUUID()}.jpg").also { rawFile.copyTo(it, overwrite = true) }
            return JavaOnlyMap().apply {
                putString("uri", Uri.fromFile(target).toString())
                putString("path", target.absolutePath)
                putString("name", outName)
                putString("mimeType", resolvedMime)
                putDouble("size", target.length().toDouble())
            }
        }

        val oriented: Bitmap = try {
            val decDispW = if (swapped) decoded.height else decoded.width
            val decDispH = if (swapped) decoded.width else decoded.height
            val sx = outW.toFloat() / decDispW.coerceAtLeast(1).toFloat()
            val sy = outH.toFloat() / decDispH.coerceAtLeast(1).toFloat()
            val m = Matrix(exifMatrix)
            if (sx < 0.995f || sy < 0.995f) {
                m.postScale(sx, sy)
            }
            if (m.isIdentity) decoded else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        } catch (_: Throwable) {
            decoded
        }
        if (oriented !== decoded) {
            decoded.recycle()
        }

        val coverB64 = bitmapToSmallCoverBase64(oriented)
        val standardWebSafeMime = lowerMime == "image/jpeg" || lowerMime == "image/png" || lowerMime == "image/webp"
        val canReuseRawDirectly = exifMatrix.isIdentity && targetScale >= 0.999f && rawLength <= MediaPlugin.imagePassthroughBytes && standardWebSafeMime

        var mainFile: File? = null
        var mainMime = "image/jpeg"
        try {
            if (!canReuseRawDirectly) {
                val keepAlphaPng = lowerMime == "image/png" && oriented.hasAlpha()
                val outExt = if (keepAlphaPng) "png" else "jpg"
                mainMime = if (keepAlphaPng) "image/png" else "image/jpeg"
                val candidate = File(dir, "cmp_${UUID.randomUUID()}.$outExt")
                FileOutputStream(candidate).use { fos ->
                    if (keepAlphaPng) {
                        oriented.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    } else {
                        oriented.compress(Bitmap.CompressFormat.JPEG, MediaPlugin.imageJpegQuality.coerceIn(1, 100), fos)
                    }
                }
                if (candidate.exists() && candidate.length() in 1L..maxBytes()) {
                    // An unrotated original in a standard format that is already smaller wins over the re-encode.
                    if (exifMatrix.isIdentity && standardWebSafeMime && rawLength <= candidate.length() && rawLength <= maxBytes()) {
                        candidate.delete()
                    } else {
                        mainFile = candidate
                    }
                } else {
                    candidate.delete()
                }
            }
        } finally {
            oriented.recycle()
        }

        val originAllowed = keepOrigin && rawLength <= maxBytes()
        val finalMain: File
        val finalMime: String
        if (mainFile != null) {
            finalMain = mainFile
            finalMime = mainMime
            if (!originAllowed && rawFile.parentFile == dir) {
                rawFile.delete()
            }
        } else {
            if (rawLength > maxBytes()) {
                if (rawFile.parentFile == dir) rawFile.delete()
                return overLimitAsset(outName, resolvedMime, rawLength, "unread")
            }
            finalMain = if (rawFile.parentFile == dir) rawFile else File(dir, "img_${UUID.randomUUID()}.jpg").also { rawFile.copyTo(it, overwrite = true) }
            finalMime = if (standardWebSafeMime) lowerMime else "image/jpeg"
        }

        return JavaOnlyMap().apply {
            putString("uri", Uri.fromFile(finalMain).toString())
            putString("path", finalMain.absolutePath)
            putString("name", outName)
            putString("mimeType", finalMime)
            putDouble("size", finalMain.length().toDouble())
            putDouble("originSize", rawLength.toDouble())
            putDouble("originWidth", dispW.toDouble())
            putDouble("originHeight", dispH.toDouble())
            if (keepOrigin) {
                if (originAllowed) {
                    val originTarget = if (rawFile.exists()) rawFile else finalMain
                    putString("originUri", Uri.fromFile(originTarget).toString())
                }
            }
            if (coverB64 != null) putString("coverBase64", coverB64)
        }
    }

    /**
     * Video processing:
     * 1. MediaMetadataRetriever gives the duration and an orientation-corrected first-frame cover (coverBase64).
     * 2. MP4s up to [MediaPlugin.videoPassthroughBytes] are returned as they are; larger files and other containers
     *    are transcoded to H.264 MP4 with MediaCodec, scaled to [MediaPlugin.videoMaxLongEdge].
     * 3. With [maxSeconds] above 0 (camera), a longer video is answered with tooLong.
     */
    private fun preparePickedVideo(
        rawFile: File,
        dir: File,
        outName: String,
        resolvedMime: String,
        maxSeconds: Int,
        albumPick: AlbumPick? = null,
    ): JavaOnlyMap? {
        val rawLength = rawFile.length()
        if (rawLength <= 0L) return null

        var durationMs = 0L
        var videoW = 0
        var videoH = 0
        var rotation = 0
        var coverB64: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(rawFile.absolutePath)
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            videoW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            videoH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            coverB64 = if (albumPick != null) albumVideoCover(albumPick, retriever) else videoCover(retriever)
        } catch (_: Throwable) {
        } finally {
            try { retriever.release() } catch (_: Throwable) {}
        }

        val acceptedSeconds = maxSeconds + 1L
        if (maxSeconds > 0 && (cameraMovieExceeds(rawFile, acceptedSeconds) ?: (durationMs > acceptedSeconds * 1000L))) {
            if (rawFile.parentFile == dir) rawFile.delete()
            return JavaOnlyMap().apply { putBoolean("tooLong", true) }
        }

        val durationSeconds = if (durationMs > 0L) max(1, (durationMs / 1000.0).roundToInt()) else 0
        val alreadyCompactMp4 = rawLength <= MediaPlugin.videoPassthroughBytes && resolvedMime.lowercase() == "video/mp4"

        var finalFile: File? = null
        var finalMime = resolvedMime
        if (!alreadyCompactMp4 && videoW > 0 && videoH > 0) {
            val compressed = File(dir, "vid_${UUID.randomUUID()}.mp4")
            val ok = VideoHardwareTranscoder.transcodeToMp4(
                inputFile = rawFile,
                outputFile = compressed,
                srcWidth = videoW,
                srcHeight = videoH,
                rotationDegrees = rotation,
                durationMs = durationMs,
            )
            if (ok && compressed.exists() && compressed.length() > 0L &&
                (compressed.length() < rawLength || rawLength > maxBytes() || resolvedMime.lowercase() != "video/mp4")
            ) {
                finalFile = compressed
                finalMime = "video/mp4"
                if (rawFile.parentFile == dir) rawFile.delete()
            } else {
                compressed.delete()
            }
        }

        if (finalFile == null) {
            if (rawLength > maxBytes()) {
                if (rawFile.parentFile == dir) rawFile.delete()
                return overLimitAsset(outName, "video/mp4", rawLength, "unread")
            }
            finalFile = if (rawFile.parentFile == dir) rawFile else File(dir, "vid_${UUID.randomUUID()}.mp4").also { rawFile.copyTo(it, overwrite = true) }
        }

        if (finalFile.length() > maxBytes()) {
            val failedLen = finalFile.length()
            finalFile.delete()
            return overLimitAsset(outName, "video/mp4", failedLen, "unread")
        }

        val normalizedName = if (finalMime == "video/mp4" && !outName.endsWith(".mp4", ignoreCase = true)) {
            outName.substringBeforeLast('.', outName) + ".mp4"
        } else {
            outName
        }

        return JavaOnlyMap().apply {
            putString("uri", Uri.fromFile(finalFile).toString())
            putString("path", finalFile.absolutePath)
            putString("name", normalizedName)
            putString("mimeType", finalMime)
            putDouble("size", finalFile.length().toDouble())
            if (durationSeconds > 0) putDouble("seconds", durationSeconds.toDouble())
            if (coverB64 != null) putString("coverBase64", coverB64)
        }
    }

    private fun decodeSmallCoverBase64(file: File, exifMatrix: Matrix): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (min(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 480) sample *= 2
            val bmp = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val oriented = if (exifMatrix.isIdentity) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, exifMatrix, true)
            if (oriented !== bmp) bmp.recycle()
            val out = bitmapToSmallCoverBase64(oriented)
            oriented.recycle()
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun albumVideoCover(pick: AlbumPick, retriever: MediaMetadataRetriever): String? = synchronized(pick) {
        albumVideoCovers.get(pick) ?: videoCover(retriever, boundedDecode = true)?.also { albumVideoCovers.put(pick, it) }
    }

    private fun videoCover(retriever: MediaMetadataRetriever, boundedDecode: Boolean = false): String? {
        val scaled = if (boundedDecode && Build.VERSION.SDK_INT >= 27)
            try { retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1080, 1080) } catch (_: Exception) { null }
        else null
        val frame = scaled ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: retriever.frameAtTime ?: return null
        return try { bitmapToSmallCoverBase64(frame) } finally { frame.recycle() }
    }

    private fun jpegCoverSize(w: Int, h: Int, shortTarget: Int = 480): android.util.Size {
        val scale = min(1f, min(shortTarget / min(w, h).toFloat(), 1080f / max(w, h).toFloat()))
        return android.util.Size((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
    }

    private fun bitmapToSmallCoverBase64(source: Bitmap, shortTarget: Int = 480, quality: Int = 78): String? {
        return try {
            val w = source.width
            val h = source.height
            if (w <= 0 || h <= 0) return null
            val size = jpegCoverSize(w, h, shortTarget)
            val cw = size.width
            val ch = size.height
            val scaled = if (cw == w && ch == h) source else Bitmap.createScaledBitmap(source, cw, ch, true)
            val baos = ByteArrayOutputStream(8192)
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            if (scaled !== source) scaled.recycle()
            val bytes = baos.toByteArray()
            if (bytes.isEmpty()) null else Base64.encodeToString(bytes, Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isSwappedExif(path: String): Boolean = try {
        when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE -> true
            else -> false
        }
    } catch (_: Exception) {
        false
    }

    private fun readExifMatrix(path: String): Matrix {
        val m = Matrix()
        try {
            when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> { m.setRotate(180f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            }
        } catch (_: Exception) {}
        return m
    }

    private fun legacyWriteGranted(): Boolean {
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(mContext, permission) == PackageManager.PERMISSION_GRANTED) return true
        HostPlugins.activity()?.let { activity ->
            activity.runOnUiThread { ActivityCompat.requestPermissions(activity, arrayOf(permission), REQUEST_CODE) }
        }
        return false
    }

    private fun write(bytes: ByteArray, type: String, name: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = mContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, type)
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("insert")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("open")
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
            true
        } else {
            @Suppress("DEPRECATION")
            val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).apply { mkdirs() }
            val file = File(directory, name)
            FileOutputStream(file).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, type)
                @Suppress("DEPRECATION") put(MediaStore.Images.Media.DATA, file.absolutePath)
            }
            mContext.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) != null
        }
    } catch (_: Exception) { false }

    companion object {
        private const val SHARE_TEMP_RETENTION_MS = 10 * 60 * 1000L
        private const val COPY_EXCEEDED = -1L
        private const val COPY_STREAM_MISSING = -2L
        private const val REQUEST_CODE = 4107
        private const val MAX_TEXT_CHARS = 8 * 1024 * 1024
        private val TEXT_NAME = Regex("^[A-Za-z0-9._-]{1,80}\\.txt$")
        private const val MAX_OPEN_SOURCE_BYTES = 512L * 1024L * 1024L
        private val OPEN_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,119}$")
        private val IMAGE_FILE_NAME = Regex("^([A-Za-z0-9_]{1,64})-([A-Za-z0-9_]{1,64})\\.(jpg|jpeg|png|gif|webp)$")
        private val imageFileExecutor by lazy { Executors.newSingleThreadExecutor() }
        private val OPEN_MIME = Regex("^[a-z0-9][a-z0-9.+-]{0,62}/[a-z0-9*][a-z0-9.+*-]{0,126}$")
        private val ioExecutor by lazy { Executors.newSingleThreadExecutor() }
        private val selectionExecutor by lazy { Executors.newSingleThreadExecutor() }
        private val thumbnailExecutor by lazy { Executors.newFixedThreadPool(2) }
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        /** [MediaPlugin.maxFileBytes], capped so a byte array of that size can exist. */
        private fun maxBytes(): Long = MediaPlugin.maxFileBytes.coerceIn(1L, Int.MAX_VALUE.toLong() - 8L)

        /**
         * Validates a Base64 payload in one linear pass (a backtracking regex over large input can overflow the ICU
         * stack on Android) and rejects oversized input before any decode buffer is allocated. An optional
         * `data:...;base64,` prefix is stripped. Returns the normalized Base64 text, or null.
         */
        @JvmStatic
        fun validateAndNormalizeBase64Payload(raw: String?, maxDecodedBytes: Long = maxBytes()): String? {
            if (raw.isNullOrEmpty() || maxDecodedBytes <= 0) return null
            val startIdx = if (raw.startsWith("data:", ignoreCase = true)) {
                val comma = raw.indexOf(',')
                if (comma <= 0 || comma > 128) return null
                val header = raw.substring(0, comma)
                if (!header.contains(";base64", ignoreCase = true)) return null
                comma + 1
            } else {
                0
            }
            val len = raw.length - startIdx
            if (len <= 0) return null
            val maxEncodedChars = ((maxDecodedBytes.toLong() + 2L) / 3L) * 4L + 4096L
            if (len.toLong() > maxEncodedChars) return null

            var significantCount = 0
            var padCount = 0
            var hasUrlSafeChar = false
            for (i in startIdx until raw.length) {
                val ch = raw[i]
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') continue
                if (ch == '=') {
                    padCount++
                    if (padCount > 2) return null
                    continue
                }
                if (padCount > 0) return null
                val valid = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') ||
                    ch == '+' || ch == '/' || ch == '-' || ch == '_'
                if (!valid) return null
                if (ch == '-' || ch == '_') hasUrlSafeChar = true
                significantCount++
            }
            if (significantCount == 0) return null
            val rem = significantCount % 4
            if (rem == 1) return null
            if (padCount > 0 && (significantCount + padCount) % 4 != 0) return null
            val estimatedBytes = (significantCount.toLong() * 3L) / 4L
            if (estimatedBytes <= 0L || estimatedBytes > maxDecodedBytes.toLong()) return null

            val slice = if (startIdx == 0) raw else raw.substring(startIdx)
            return if (!hasUrlSafeChar) slice else slice.replace('-', '+').replace('_', '/')
        }

        private fun decodeValidatedBase64(normalized: String, maxDecodedBytes: Long): ByteArray? = try {
            val bytes = Base64.decode(normalized, Base64.DEFAULT)
            if (bytes != null && bytes.isNotEmpty() && bytes.size <= maxDecodedBytes) bytes else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** MMR can include AAC priming even when the MP4 movie ends exactly at the accepted duration. */
private fun cameraMovieExceeds(file: File, seconds: Long): Boolean? = try {
    RandomAccessFile(file, "r").use { input ->
        fun uint32() = input.readInt().toLong() and 0xffffffffL
        // On success the file pointer is at the payload. Seek over mdat without loading the video.
        fun boxEnd(type: Int, parentEnd: Long): Long? {
            while (parentEnd - input.filePointer >= 8L) {
                val start = input.filePointer
                val size32 = uint32()
                val id = input.readInt()
                val size = when (size32) {
                    0L -> parentEnd - start
                    1L -> if (parentEnd - start >= 16L) input.readLong() else return null
                    else -> size32
                }
                if (size < input.filePointer - start || size > parentEnd - start) return null
                if (id == type) return start + size
                input.seek(start + size)
            }
            return null
        }
        val movieEnd = boxEnd(0x6d6f6f76, input.length()) ?: return@use null // moov
        val headerEnd = boxEnd(0x6d766864, movieEnd) ?: return@use null // mvhd
        val body = input.filePointer
        if (body == headerEnd) return@use null
        val version = input.readUnsignedByte()
        if (version !in 0..1 || headerEnd - body < (if (version == 1) 32L else 20L)) return@use null
        input.seek(body + if (version == 1) 20L else 12L)
        val scale = uint32()
        val ticks = if (version == 1) input.readLong() else uint32()
        if (scale == 0L || ticks <= 0L || (version == 0 && ticks == 0xffffffffL)) null
        else ticks > seconds * scale
    }
} catch (_: IOException) {
    null
}

/**
 * Small hardware video transcoder on MediaCodec + SurfaceTexture + EGL14 + MediaMuxer:
 * - the video track is decoded in hardware, scaled on the GPU to [MediaPlugin.videoMaxLongEdge] (16-aligned) and
 *   encoded as H.264;
 * - the audio track is copied through MediaExtractor -> MediaMuxer without re-encoding;
 * - the bit rate follows the duration so the output stays near [MediaPlugin.videoTargetBytes]
 *   (at most [MediaPlugin.videoMaxBitrate]); any failure falls back to the original.
 */
private object VideoHardwareTranscoder {
    private const val TIMEOUT_US = 10_000L

    fun transcodeToMp4(
        inputFile: File,
        outputFile: File,
        srcWidth: Int,
        srcHeight: Int,
        rotationDegrees: Int,
        durationMs: Long,
    ): Boolean {
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var glBridge: GlTranscodeSurface? = null
        val glThread = HandlerThread("lynativekit-video-transcode").apply { start() }
        val deadline = SystemClock.uptimeMillis() + MediaPlugin.videoTranscodeTimeoutMs

        try {
            val normRot = ((rotationDegrees % 360) + 360) % 360
            val dispW = if (normRot == 90 || normRot == 270) srcHeight else srcWidth
            val dispH = if (normRot == 90 || normRot == 270) srcWidth else srcHeight
            val longSide = max(dispW, dispH).coerceAtLeast(16)
            val scale = min(1f, MediaPlugin.videoMaxLongEdge.coerceAtLeast(160).toFloat() / longSide.toFloat())
            val outW = (((dispW * scale).roundToInt() / 16) * 16).coerceAtLeast(160)
            val outH = (((dispH * scale).roundToInt() / 16) * 16).coerceAtLeast(160)

            val durationSec = (durationMs / 1000.0).coerceAtLeast(1.0)
            val budgetTotalBps = ((MediaPlugin.videoTargetBytes.toDouble() * 8.0) / durationSec).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
            val targetBitrate = min(MediaPlugin.videoMaxBitrate, (budgetTotalBps - 160_000).coerceAtLeast(350_000))

            videoExtractor = MediaExtractor().apply { setDataSource(inputFile.absolutePath) }
            val videoTrackIdx = selectTrack(videoExtractor, "video/")
            if (videoTrackIdx < 0) return false
            videoExtractor.selectTrack(videoTrackIdx)
            val inVideoFormat = videoExtractor.getTrackFormat(videoTrackIdx)
            val inVideoMime = inVideoFormat.getString(MediaFormat.KEY_MIME) ?: return false

            var inAudioFormat: MediaFormat? = null
            audioExtractor = MediaExtractor().apply { setDataSource(inputFile.absolutePath) }
            val candidateAudio = selectTrack(audioExtractor, "audio/")
            if (candidateAudio >= 0) {
                val fmt = audioExtractor.getTrackFormat(candidateAudio)
                val aMime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (aMime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    inAudioFormat = fmt
                    audioExtractor.selectTrack(candidateAudio)
                }
            }

            val outVideoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(outVideoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()

            glBridge = GlTranscodeSurface(encoderInputSurface, outW, outH, Handler(glThread.looper))

            decoder = MediaCodec.createDecoderByType(inVideoMime).apply {
                configure(inVideoFormat, glBridge.decoderOutputSurface, null, 0)
                start()
            }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var muxVideoTrack = -1
            var muxAudioTrack = -1

            while (!encoderDone) {
                if (SystemClock.uptimeMillis() > deadline) return false

                // 1. Feed the decoder as many samples as it takes (0 us, non-blocking; stop when its input queue is full).
                while (!inputDone) {
                    val inBufIdx = decoder.dequeueInputBuffer(0L)
                    if (inBufIdx < 0) break
                    val inBuf = decoder.getInputBuffer(inBufIdx) ?: break
                    val sampleSize = videoExtractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inBufIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = videoExtractor.sampleTime.coerceAtLeast(0L)
                        decoder.queueInputBuffer(inBufIdx, 0, sampleSize, pts, 0)
                        videoExtractor.advance()
                    }
                }

                // 2. Take one decoded frame and render it to the encoder's input Surface.
                if (!decoderDone) {
                    val decStatus = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (decStatus >= 0) {
                        val doRender = decInfo.size > 0
                        decoder.releaseOutputBuffer(decStatus, doRender)
                        if (doRender && glBridge.awaitNewImage(500L)) {
                            glBridge.drawImage(decInfo.presentationTimeUs * 1000L)
                        }
                        if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                // 3. Drain every H.264 packet the encoder has produced into the muxer.
                while (!encoderDone) {
                    val encStatus = encoder.dequeueOutputBuffer(encInfo, if (decoderDone) TIMEOUT_US else 0L)
                    when {
                        encStatus == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) return false
                            muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                            if (inAudioFormat != null) {
                                muxAudioTrack = muxer.addTrack(inAudioFormat)
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                        encStatus >= 0 -> {
                            val encodedData = encoder.getOutputBuffer(encStatus)!!
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                encInfo.size = 0
                            }
                            if (encInfo.size > 0 && muxerStarted) {
                                encodedData.position(encInfo.offset)
                                encodedData.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(muxVideoTrack, encodedData, encInfo)
                            }
                            encoder.releaseOutputBuffer(encStatus, false)
                            if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                encoderDone = true
                            }
                        }
                        else -> break
                    }
                }
            }

            if (muxerStarted && muxAudioTrack >= 0) {
                val audioBuf = ByteBuffer.allocateDirect(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (SystemClock.uptimeMillis() <= deadline) {
                    val size = audioExtractor.readSampleData(audioBuf, 0)
                    if (size < 0) break
                    audioInfo.offset = 0
                    audioInfo.size = size
                    audioInfo.presentationTimeUs = audioExtractor.sampleTime.coerceAtLeast(0L)
                    audioInfo.flags = if ((audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(muxAudioTrack, audioBuf, audioInfo)
                    audioExtractor.advance()
                }
            }

            return muxerStarted && outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            return false
        } finally {
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { glBridge?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { videoExtractor?.release() } catch (_: Throwable) {}
            try { audioExtractor?.release() } catch (_: Throwable) {}
            try { glThread.quitSafely() } catch (_: Throwable) {}
        }
    }

    private fun selectTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }
}

private class GlTranscodeSurface(
    private val encoderInputSurface: Surface,
    private val width: Int,
    private val height: Int,
    frameHandler: Handler,
) : SurfaceTexture.OnFrameAvailableListener {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var surfaceTexture: SurfaceTexture
    val decoderOutputSurface: Surface

    private val frameSync = Object()
    private var frameAvailable = false

    private var program = 0
    private var textureId = 0
    private var uMVPMatrixHandle = 0
    private var uSTMatrixHandle = 0
    private var aPositionHandle = 0
    private var aTextureHandle = 0
    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16)
    private val triangleVertices: FloatBuffer

    init {
        val verticesData = floatArrayOf(
            -1.0f, -1.0f, 0f, 0f, 0f,
            1.0f, -1.0f, 0f, 1f, 0f,
            -1.0f, 1.0f, 0f, 0f, 1f,
            1.0f, 1.0f, 0f, 1f, 1f,
        )
        triangleVertices = ByteBuffer.allocateDirect(verticesData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(verticesData); position(0) }
        loadUnitMatrix(mvpMatrix)
        loadUnitMatrix(stMatrix)

        setupEgl()
        makeCurrent()
        setupGl()

        surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setOnFrameAvailableListener(this, frameHandler)
        decoderOutputSurface = Surface(surfaceTexture)
    }

    private fun setupEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize")
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0) || numConfigs[0] <= 0) {
            error("eglChooseConfig")
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderInputSurface, surfAttribs, 0)
    }

    private fun makeCurrent() {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) error("eglMakeCurrent")
    }

    private fun setupGl() {
        val vertexShader = compileShader(
            GLES20.GL_VERTEX_SHADER,
            """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
            """.trimIndent(),
        )
        val fragmentShader = compileShader(
            GLES20.GL_FRAGMENT_SHADER,
            """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
            """.trimIndent(),
        )
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uMVPMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        synchronized(frameSync) {
            frameAvailable = true
            frameSync.notifyAll()
        }
    }

    fun awaitNewImage(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        synchronized(frameSync) {
            while (!frameAvailable) {
                val remain = deadline - SystemClock.uptimeMillis()
                if (remain <= 0L) return false
                frameSync.wait(remain)
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
        return true
    }

    fun drawImage(presentationTimeNs: Long) {
        surfaceTexture.getTransformMatrix(stMatrix)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        triangleVertices.position(0)
        GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, triangleVertices)
        GLES20.glEnableVertexAttribArray(aPositionHandle)

        triangleVertices.position(3)
        GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, triangleVertices)
        GLES20.glEnableVertexAttribArray(aTextureHandle)

        GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    fun release() {
        try { decoderOutputSurface.release() } catch (_: Throwable) {}
        try { surfaceTexture.release() } catch (_: Throwable) {}
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        try { encoderInputSurface.release() } catch (_: Throwable) {}
    }
}

/** Column-major 4×4 unit matrix (same as android.opengl.Matrix's identity setter). */
private fun loadUnitMatrix(m: FloatArray) {
    java.util.Arrays.fill(m, 0, 16, 0f)
    m[0] = 1f; m[5] = 1f; m[10] = 1f; m[15] = 1f
}
