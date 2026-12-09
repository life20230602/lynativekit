package io.lynativekit.scan

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.LynxProp
import com.lynx.tasm.behavior.ui.LynxUI

/**
 * `<qr-camera active="true" torch="false"/>` 实时相机扫码取景组件：
 * 使用 TextureView 承载 Camera2 实时画面，保证上层 Lynx 遮罩、扫描线与按钮正常透明叠加。
 */
class ScanCameraView(context: LynxContext) :
    LynxUI<FrameLayout>(context),
    TextureView.SurfaceTextureListener,
    View.OnAttachStateChangeListener,
    View.OnLayoutChangeListener {
    private var textureView: TextureView? = null
    private var activeFlag = true
    private var torchFlag = false

    override fun createView(context: Context): FrameLayout = FrameLayout(context).also { frame ->
        val tv = TextureView(context).apply {
            isOpaque = true
            surfaceTextureListener = this@ScanCameraView
        }
        textureView = tv
        frame.addView(
            tv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        frame.addOnAttachStateChangeListener(this)
        frame.addOnLayoutChangeListener(this)
    }

    @LynxProp(name = "active")
    fun setActive(value: Boolean) {
        activeFlag = value
        textureView?.let { ScanController.updateState(it, activeFlag, torchFlag) }
    }

    @LynxProp(name = "torch")
    fun setTorch(value: Boolean) {
        torchFlag = value
        textureView?.let { ScanController.updateState(it, activeFlag, torchFlag) }
    }

    override fun onViewAttachedToWindow(v: View) {
        textureView?.let { ScanController.bindTextureView(it, activeFlag, torchFlag) }
    }

    override fun onViewDetachedFromWindow(v: View) {
        textureView?.let { ScanController.unbindTextureView(it) }
    }

    override fun onLayoutChange(
        v: View?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        oldLeft: Int,
        oldTop: Int,
        oldRight: Int,
        oldBottom: Int,
    ) {
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) {
            textureView?.let { ScanController.onTextureReady(it) }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        textureView?.let {
            ScanController.bindTextureView(it, activeFlag, torchFlag)
            ScanController.onTextureReady(it)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        textureView?.let { ScanController.onTextureReady(it) }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        textureView?.let { ScanController.unbindTextureView(it) }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    override fun destroy() {
        mView.removeOnAttachStateChangeListener(this)
        mView.removeOnLayoutChangeListener(this)
        textureView?.let {
            it.surfaceTextureListener = null
            ScanController.unbindTextureView(it)
        }
        textureView = null
        super.destroy()
    }
}
