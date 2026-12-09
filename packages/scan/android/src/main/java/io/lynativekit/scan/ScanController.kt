package io.lynativekit.scan

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import java.lang.ref.WeakReference
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Live camera QR scanning and album QR recognition:
 * - Camera2 + TextureView live preview, with torch and continuous autofocus;
 * - pure-Java ZXing QRCodeReader on a background thread for preview frames and album pictures (no GMS, no extra .so).
 */
object ScanController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val albumExecutor = Executors.newSingleThreadExecutor()
    private val lock = Any()

    @Volatile
    private var boundViewRef: WeakReference<TextureView>? = null
    @Volatile
    private var desiredActive = false
    @Volatile
    private var desiredTorch = false
    @Volatile
    private var hostResumed = true
    @Volatile
    private var sessionToken = 0L

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size = Size(1280, 720)
    private var sensorOrientation = 90
    private var hasFlashUnit = false
    private var openingToken = -1L

    private val frameDecoding = AtomicBoolean(false)
    @Volatile
    private var lastFrameDecodeAt = 0L
    @Volatile
    private var lastEmittedText = ""
    @Volatile
    private var lastEmittedAt = 0L

    private val decodeHints: Map<DecodeHintType, Any> = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
        put(DecodeHintType.TRY_HARDER, java.lang.Boolean.TRUE)
        put(DecodeHintType.CHARACTER_SET, "UTF-8")
    }

    fun bindTextureView(view: TextureView, active: Boolean, torch: Boolean) {
        mainHandler.post {
            val prev = boundViewRef?.get()
            if (prev !== view) {
                sessionToken++
                stopCameraOnThread()
                boundViewRef = WeakReference(view)
            }
            desiredActive = active
            desiredTorch = torch
            syncCameraState()
        }
    }

    fun updateState(view: TextureView, active: Boolean, torch: Boolean) {
        mainHandler.post {
            if (boundViewRef?.get() !== view && active) {
                sessionToken++
                boundViewRef = WeakReference(view)
            }
            val torchChanged = desiredTorch != torch
            desiredActive = active
            desiredTorch = torch
            if (!active) {
                if (boundViewRef?.get() === view) {
                    sessionToken++
                    stopCameraOnThread()
                }
                return@post
            }
            if (cameraDevice != null && captureSession != null) {
                if (torchChanged) applyRepeatingRequestOnThread()
                applyPreviewTransform(view)
            } else {
                syncCameraState()
            }
        }
    }

    fun onTextureReady(view: TextureView) {
        mainHandler.post {
            if (boundViewRef?.get() === view) {
                applyPreviewTransform(view)
                syncCameraState()
            }
        }
    }

    fun unbindTextureView(view: TextureView) {
        mainHandler.post {
            if (boundViewRef?.get() === view) {
                sessionToken++
                boundViewRef = null
                desiredActive = false
                desiredTorch = false
                stopCameraOnThread()
            }
        }
    }

    fun onHostResumed() {
        mainHandler.post {
            hostResumed = true
            syncCameraState()
        }
    }

    fun onHostPaused() {
        mainHandler.post {
            sessionToken++
            hostResumed = false
            stopCameraOnThread()
        }
    }

    fun releaseAll() {
        mainHandler.post {
            sessionToken++
            boundViewRef = null
            desiredActive = false
            desiredTorch = false
            stopCameraOnThread()
            synchronized(lock) {
                cameraThread?.quitSafely()
                cameraThread = null
                cameraHandler = null
            }
        }
    }

    fun canFlash(context: Context): Boolean {
        return try {
            val manager = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
            val id = selectCameraId(manager) ?: return false
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (_: Exception) {
            false
        }
    }

    fun setTorchFromModule(context: Context, enabled: Boolean): Boolean {
        if (!canFlash(context)) return false
        mainHandler.post {
            desiredTorch = enabled
            applyRepeatingRequestOnThread()
        }
        return true
    }

    private fun ensureCameraHandler(): Handler {
        synchronized(lock) {
            val existing = cameraHandler
            if (existing != null && cameraThread?.isAlive == true) return existing
            val thread = HandlerThread("QrScannerCamera").apply { start() }
            val handler = Handler(thread.looper)
            cameraThread = thread
            cameraHandler = handler
            return handler
        }
    }

    private fun syncCameraState() {
        val view = boundViewRef?.get()
        if (!desiredActive || !hostResumed || view == null || !view.isAttachedToWindow || !view.isAvailable || view.width <= 0 || view.height <= 0) {
            sessionToken++
            stopCameraOnThread()
            return
        }
        if (ContextCompat.checkSelfPermission(view.context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            sessionToken++
            stopCameraOnThread()
            return
        }
        val surfaceTexture = view.surfaceTexture ?: return
        val token = sessionToken
        ensureCameraHandler().post {
            openCameraInternal(token, view.context.applicationContext, surfaceTexture, view)
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(token: Long, appContext: Context, surfaceTexture: SurfaceTexture, view: TextureView) {
        if (token != sessionToken || !desiredActive || !hostResumed || boundViewRef?.get() !== view || !view.isAttachedToWindow) {
            return
        }
        if (cameraDevice != null || openingToken == token) return
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = selectCameraId(manager) ?: return
        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            hasFlashUnit = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            previewSize = chooseOptimalSize(map?.getOutputSizes(SurfaceTexture::class.java), 1280, 720)
            val analysisSize = chooseOptimalSize(map?.getOutputSizes(ImageFormat.YUV_420_888), 1280, 720)

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            mainHandler.post { applyPreviewTransform(view) }

            val handler = ensureCameraHandler()
            imageReader?.close()
            val reader = ImageReader.newInstance(analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ r -> onFrameAvailable(r) }, handler)
            imageReader = reader

            openingToken = token
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (openingToken == token) openingToken = -1L
                    if (token != sessionToken || !desiredActive || !hostResumed || boundViewRef?.get() !== view || !view.isAttachedToWindow) {
                        try { camera.close() } catch (_: Exception) {}
                        return
                    }
                    cameraDevice = camera
                    startCaptureSession(token, camera, surfaceTexture, reader.surface)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    if (openingToken == token) openingToken = -1L
                    try { camera.close() } catch (_: Exception) {}
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    if (openingToken == token) openingToken = -1L
                    try { camera.close() } catch (_: Exception) {}
                    if (cameraDevice === camera) cameraDevice = null
                }
            }, handler)
        } catch (_: Exception) {
            if (openingToken == token) openingToken = -1L
        }
    }

    private fun startCaptureSession(token: Long, camera: CameraDevice, surfaceTexture: SurfaceTexture, analysisSurface: Surface) {
        try {
            previewSurface?.release()
            val pSurface = Surface(surfaceTexture)
            previewSurface = pSurface
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                addTarget(analysisSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(
                    CaptureRequest.FLASH_MODE,
                    if (desiredTorch && hasFlashUnit) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                )
            }
            previewBuilder = builder
            val handler = ensureCameraHandler()
            @Suppress("DEPRECATION")
            camera.createCaptureSession(listOf(pSurface, analysisSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (token != sessionToken || !desiredActive || !hostResumed || cameraDevice !== camera) {
                        try { session.close() } catch (_: Exception) {}
                        if (cameraDevice === camera) {
                            try { camera.close() } catch (_: Exception) {}
                            cameraDevice = null
                        }
                        return
                    }
                    captureSession = session
                    applyRepeatingRequestInternal()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    try { session.close() } catch (_: Exception) {}
                }
            }, handler)
        } catch (_: Exception) {
            // Close the CameraDevice as soon as the preview surface is released or taken, so the camera light does not stay on in the background.
            try { camera.close() } catch (_: Exception) {}
            if (cameraDevice === camera) cameraDevice = null
        }
    }

    private fun applyRepeatingRequestOnThread() {
        val handler = cameraHandler ?: return
        handler.post { applyRepeatingRequestInternal() }
    }

    private fun applyRepeatingRequestInternal() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (desiredTorch && hasFlashUnit) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (_: Exception) {
        }
    }

    private fun stopCameraOnThread() {
        val handler = cameraHandler ?: return
        handler.post {
            openingToken = -1L
            try { captureSession?.close() } catch (_: Exception) {}
            captureSession = null
            previewBuilder = null
            try { cameraDevice?.close() } catch (_: Exception) {}
            cameraDevice = null
            try { imageReader?.close() } catch (_: Exception) {}
            imageReader = null
            try { previewSurface?.release() } catch (_: Exception) {}
            previewSurface = null
        }
    }

    private fun applyPreviewTransform(view: TextureView) {
        val vw = view.width
        val vh = view.height
        if (vw <= 0 || vh <= 0) return
        val wm = view.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        @Suppress("DEPRECATION")
        val rotation = wm?.defaultDisplay?.rotation ?: Surface.ROTATION_0
        val swapped = (rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180) &&
            (sensorOrientation == 90 || sensorOrientation == 270)
        val bw = if (swapped) previewSize.height else previewSize.width
        val bh = if (swapped) previewSize.width else previewSize.height
        if (bw <= 0 || bh <= 0) return
        val viewRatio = vw.toFloat() / vh.toFloat()
        val bufRatio = bw.toFloat() / bh.toFloat()
        val sx: Float
        val sy: Float
        if (bufRatio > viewRatio) {
            sx = bufRatio / viewRatio
            sy = 1f
        } else {
            sx = 1f
            sy = viewRatio / bufRatio
        }
        val matrix = Matrix()
        matrix.setScale(sx, sy, vw / 2f, vh / 2f)
        view.setTransform(matrix)
    }

    private fun onFrameAvailable(reader: ImageReader) {
        val image: Image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrameDecodeAt < 120L || !frameDecoding.compareAndSet(false, true)) return
            lastFrameDecodeAt = now
            val width = image.width
            val height = image.height
            val plane = image.planes.firstOrNull() ?: run {
                frameDecoding.set(false)
                return
            }
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val luma = ByteArray(width * height)
            if (pixelStride == 1 && rowStride == width) {
                buffer.get(luma, 0, width * height)
            } else {
                val rowBuf = ByteArray(rowStride)
                for (row in 0 until height) {
                    val pos = row * rowStride
                    if (pos >= buffer.limit()) break
                    buffer.position(pos)
                    val len = minOf(rowStride, buffer.remaining())
                    buffer.get(rowBuf, 0, len)
                    if (pixelStride == 1) {
                        System.arraycopy(rowBuf, 0, luma, row * width, minOf(width, len))
                    } else {
                        var dst = row * width
                        var src = 0
                        var col = 0
                        while (col < width && src < len) {
                            luma[dst++] = rowBuf[src]
                            src += pixelStride
                            col++
                        }
                    }
                }
            }
            try {
                val text = decodePlanarYuv(luma, width, height)
                if (!text.isNullOrEmpty()) {
                    val emitNow = SystemClock.uptimeMillis()
                    if (text != lastEmittedText || emitNow - lastEmittedAt >= 900L) {
                        lastEmittedText = text
                        lastEmittedAt = emitNow
                        HostPlugins.emit("scanCode", JavaOnlyMap().apply { putString("text", text) })
                    }
                }
            } finally {
                frameDecoding.set(false)
            }
        } catch (_: Exception) {
            frameDecoding.set(false)
        } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    private fun decodePlanarYuv(luma: ByteArray, width: Int, height: Int): String? {
        val qrReader = QRCodeReader()
        if (width >= 240 && height >= 240) {
            val cw = (width * 3) / 4
            val ch = (height * 3) / 4
            val cx = (width - cw) / 2
            val cy = (height - ch) / 2
            val center = PlanarYUVLuminanceSource(luma, width, height, cx, cy, cw, ch, false)
            decodeSource(qrReader, center)?.let { return it }
        }
        val full = PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
        return decodeSource(qrReader, full)
    }

    private fun decodeSource(qrReader: QRCodeReader, source: LuminanceSource): String? {
        try {
            val res = qrReader.decode(BinaryBitmap(HybridBinarizer(source)), decodeHints)
            if (!res.text.isNullOrEmpty()) return res.text
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
        }
        try {
            val res = qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), decodeHints)
            if (!res.text.isNullOrEmpty()) return res.text
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
        }
        try {
            val inverted = source.invert()
            val res = qrReader.decode(BinaryBitmap(HybridBinarizer(inverted)), decodeHints)
            if (!res.text.isNullOrEmpty()) return res.text
        } catch (_: Exception) {
        } finally {
            qrReader.reset()
        }
        return null
    }

    fun decodeAlbumUriAsync(context: Context, uri: Uri, callback: (status: String, text: String?) -> Unit) {
        val appContext = context.applicationContext
        albumExecutor.execute {
            try {
                val bitmap = loadOrientedBitmap(appContext, uri)
                if (bitmap == null) {
                    mainHandler.post { callback("error", null) }
                    return@execute
                }
                val text = try {
                    decodeBitmap(bitmap)
                } finally {
                    bitmap.recycle()
                }
                mainHandler.post {
                    if (!text.isNullOrEmpty()) callback("ok", text) else callback("empty", "")
                }
            } catch (_: Exception) {
                mainHandler.post { callback("error", null) }
            }
        }
    }

    private fun loadOrientedBitmap(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val maxSide = max(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > 1600) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) } ?: return null
        val rotation = try {
            resolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Exception) { 0f }
        if (rotation == 0f) return raw
        val matrix = Matrix().apply { postRotate(rotation) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    private fun decodeBitmap(bitmap: Bitmap): String? {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        return decodeSource(QRCodeReader(), source)
    }

    private fun selectCameraId(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        for (id in ids) {
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
        }
        return ids.firstOrNull()
    }

    private fun chooseOptimalSize(sizes: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(targetW, targetH)
        var best = sizes[0]
        var bestScore = Int.MAX_VALUE
        for (s in sizes) {
            if (s.width > 1920 || s.height > 1920 || s.width < 320 || s.height < 240) continue
            val score = abs(s.width - targetW) + abs(s.height - targetH)
            if (score < bestScore) {
                bestScore = score
                best = s
            }
        }
        return best
    }
}
