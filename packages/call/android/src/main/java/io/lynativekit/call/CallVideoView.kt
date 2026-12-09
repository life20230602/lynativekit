package io.lynativekit.call

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.LynxProp
import com.lynx.tasm.behavior.ui.LynxUI

/**
 * Video slots `<agora-video local="true"/>` and `<agora-video uid="…"/>`: they register their position with
 * `RtcWebHost` and keep it in sync; one WebRTC `WebView` renders the local preview and the remote video into them.
 */
class CallVideoView(context: LynxContext) :
    LynxUI<FrameLayout>(context),
    RtcWebHost.SurfaceBinding,
    View.OnAttachStateChangeListener,
    View.OnLayoutChangeListener {
    private var localFlag = false
    private var uidValue = 0L

    override val isLocal: Boolean get() = localFlag
    override val remoteUid: Long get() = uidValue
    override val hostView: FrameLayout get() = mView

    // The LynxUI constructor calls createView() before this class's properties are initialized, so `this` implements
    // the listener interfaces and nothing here may read a property of this class.
    override fun createView(context: Context): FrameLayout = FrameLayout(context).also { frame ->
        frame.addOnAttachStateChangeListener(this)
        frame.addOnLayoutChangeListener(this)
    }

    override fun onViewAttachedToWindow(v: View) {
        RtcWebHost.registerSurface(this)
        v.post { RtcWebHost.updateSurface() }
    }

    override fun onViewDetachedFromWindow(v: View) {
        RtcWebHost.updateSurface()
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
            RtcWebHost.updateSurface()
        }
    }

    @LynxProp(name = "local")
    fun setLocal(value: Boolean) {
        if (localFlag != value) {
            localFlag = value
            bind()
        }
    }

    @LynxProp(name = "uid")
    fun setUid(value: Double) {
        val next = value.toLong()
        if (uidValue != next) {
            uidValue = next
            bind()
        }
    }

    @LynxProp(name = "bind")
    fun setBind(@Suppress("UNUSED_PARAMETER") value: String?) {
        bind()
    }

    override fun onLayoutUpdated() {
        super.onLayoutUpdated()
        mView.post { RtcWebHost.updateSurface() }
    }

    private fun bind() {
        if (!localFlag && uidValue == 0L) {
            RtcWebHost.unregisterSurface(this)
            return
        }
        RtcWebHost.registerSurface(this)
        mView.post { RtcWebHost.updateSurface() }
    }

    override fun destroy() {
        mView.removeOnAttachStateChangeListener(this)
        mView.removeOnLayoutChangeListener(this)
        RtcWebHost.unregisterSurface(this)
        super.destroy()
    }
}
