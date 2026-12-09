package io.lynativekit.call

import android.content.Context
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyMap
import com.lynx.react.bridge.ReadableMap

/**
 * Call module (default module name `HostCall`): initialize, configureVideo, join, leave, enableMicrophone,
 * setSpeakerphone, enableCamera, switchCamera and renewToken answer `{ok:true[, engineId]}` or
 * `{ok:false, code, message}`; setCallAlert has no callback. Call events reach JS as the rtc event (default
 * `hostRtc`) `{type, engineId, ...}`. The media layer is [RtcWebHost] (the Agora web SDK in a system WebView).
 */
class CallModule(context: Context) : LynxModule(context) {
    @LynxMethod
    fun initialize(appId: String?, callback: Callback?) {
        if (appId.isNullOrBlank()) return fail(callback, -2, "appId")
        RtcWebHost.initialize(mContext, appId) { success, code, msg, sessionId ->
            if (success) ok(callback, sessionId) else fail(callback, code, msg)
        }
    }

    @LynxMethod
    fun configureVideo(video: Boolean, callback: Callback?) {
        RtcWebHost.configureVideo(video) { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun join(params: ReadableMap?, callback: Callback?) {
        val token = params?.getString("token") ?: ""
        val channel = params?.getString("channel") ?: ""
        if (channel.isEmpty()) return fail(callback, -2, "channel")
        val account = if (params?.hasKey("account") == true) params.getString("account") else null
        val uid = if (params?.hasKey("uid") == true) params.getDouble("uid").toLong() else 0L
        RtcWebHost.join(mContext, token, channel, uid, account) { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun leave(callback: Callback?) {
        CallAlert.stop(mContext)
        RtcWebHost.leave { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    /** Before a call connects: incoming ringtone and vibration (incoming), ringback (outgoing), or stop (off). */
    @LynxMethod
    fun setCallAlert(mode: String?) {
        CallAlert.setMode(mContext, mode)
    }

    @LynxMethod
    fun enableMicrophone(enabled: Boolean, callback: Callback?) {
        RtcWebHost.enableMicrophone(enabled) { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun setSpeakerphone(enabled: Boolean, callback: Callback?) {
        RtcWebHost.setSpeakerphone(mContext, enabled) { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun enableCamera(enabled: Boolean, callback: Callback?) {
        RtcWebHost.enableCamera(enabled) { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun switchCamera(callback: Callback?) {
        RtcWebHost.switchCamera { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    @LynxMethod
    fun renewToken(token: String?, callback: Callback?) {
        RtcWebHost.renewToken(token ?: "") { ok, code, msg ->
            reply(callback, ok, code, msg)
        }
    }

    private fun reply(callback: Callback?, ok: Boolean, code: Int, message: String) {
        if (ok) ok(callback) else fail(callback, code, message)
    }

    private fun ok(callback: Callback?, sessionId: Int? = null) {
        callback?.invoke(JavaOnlyMap().apply {
            putBoolean("ok", true)
            if (sessionId != null) putString("engineId", sessionId.toString())
        })
    }

    private fun fail(callback: Callback?, code: Int, message: String) {
        callback?.invoke(JavaOnlyMap().apply {
            putBoolean("ok", false)
            putInt("code", code)
            putString("message", message)
        })
    }
}
