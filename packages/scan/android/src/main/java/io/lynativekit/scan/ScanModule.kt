package io.lynativekit.scan

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyMap
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import io.lynativekit.core.HostPlugins

/**
 * Scan module (default module name `HostScan`), same JS contract as iOS: camera permission state and request, torch, system settings, QR codes in album pictures.
 * Live results reach JS as the scanCode event (default `hostScanCode`) `{text}`; the viewfinder is the `<qr-camera>` element.
 */
class ScanModule(context: Context) : LynxModule(context) {
    private fun prefs() = mContext.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)


    @LynxMethod
    fun cameraPermission(callback: Callback?) {
        val granted = ContextCompat.checkSelfPermission(mContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            callback?.invoke("granted")
            return
        }
        val asked = prefs().getBoolean(KEY_CAMERA_ASKED, false)
        if (!asked) {
            callback?.invoke("explain")
            return
        }
        val activity: Activity? = HostPlugins.activity()
        val canAskAgain = activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA) } ?: true
        callback?.invoke(if (canAskAgain) "denied" else "permanently-denied")
    }

    @LynxMethod
    fun requestCamera(callback: Callback?) {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            callback?.invoke("granted")
            return
        }
        val activity = HostPlugins.activity()
        if (activity == null) {
            callback?.invoke("denied")
            return
        }
        prefs().edit().putBoolean(KEY_CAMERA_ASKED, true).apply()
        HostPlugins.requestPermission(Manifest.permission.CAMERA) { granted ->
            if (granted) {
                callback?.invoke("granted")
            } else {
                val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
                callback?.invoke(if (canAskAgain) "denied" else "permanently-denied")
            }
        }
    }

    @LynxMethod
    fun canFlash(callback: Callback?) {
        callback?.invoke(ScanController.canFlash(mContext))
    }

    @LynxMethod
    fun setFlash(enabled: Boolean, callback: Callback?) {
        callback?.invoke(ScanController.setTorchFromModule(mContext, enabled))
    }

    @LynxMethod
    fun openSettings(callback: Callback?) {
        val activity: Activity? = HostPlugins.activity()
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", mContext.packageName, null),
            )
            if (activity != null) {
                activity.runOnUiThread {
                    try { activity.startActivity(intent); callback?.invoke(true) }
                    catch (_: Exception) { callback?.invoke(false) }
                }
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                mContext.startActivity(intent)
                callback?.invoke(true)
            }
        } catch (_: Exception) {
            callback?.invoke(false)
        }
    }

    @LynxMethod
    fun pickQrFromAlbum(callback: Callback?) {
        val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        HostPlugins.launchForResult(ActivityResultContracts.PickVisualMedia(), request, {
            callback?.invoke(JavaOnlyMap().apply { putString("status", "error") })
        }) { first ->
            if (first == null) {
                callback?.invoke(JavaOnlyMap().apply { putString("status", "cancelled") })
                return@launchForResult
            }
            ScanController.decodeAlbumUriAsync(mContext, first) { status, text ->
                callback?.invoke(JavaOnlyMap().apply {
                    putString("status", status)
                    if (text != null) putString("text", text)
                })
            }
        }
    }

    private companion object {
        const val PREFS_NAME = "lynativekit_scan"
        const val KEY_CAMERA_ASKED = "camera_asked"
    }
}
