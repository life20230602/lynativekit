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
 * 扫码模块（默认模块名 `HostScan`），与 iOS 同一 JS 契约：相机权限查询/申请、闪光灯、系统设置跳转、相册选图识别二维码。
 * 实时识别结果经 scanCode 事件（默认 `hostScanCode`）`{text}` 交给 JS，取景画面是 `<qr-camera>` 元素。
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
