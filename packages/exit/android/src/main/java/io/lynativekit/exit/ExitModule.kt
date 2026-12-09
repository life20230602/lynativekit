package io.lynativekit.exit

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import io.lynativekit.core.HostPlugins

/** Module `HostExit`: exit, backResult, reloadPage, play. See [ExitPlugin]. */
class ExitModule(context: Context) : LynxModule(context) {
    /** Finishes the host task. */
    @LynxMethod
    fun exit() {
        val activity = HostPlugins.activity() ?: return
        activity.runOnUiThread { activity.finishAndRemoveTask() }
    }

    /** JS reports whether it consumed the hardware back key for request [token]. */
    @LynxMethod
    fun backResult(token: Int, handled: Boolean) {
        HostPlugins.runOnMain { ExitPlugin.onBackResult(token, handled) }
    }

    /** Rebuilds the page; answers "ok" before rebuilding, "fail" when there is no host page. */
    @LynxMethod
    fun reloadPage(callback: Callback?) {
        val activity = HostPlugins.activity() ?: run {
            callback?.invoke("fail")
            return
        }
        callback?.invoke("ok")
        activity.runOnUiThread { ExitPlugin.reloader(activity) }
    }

    /**
     * Plays an https audio file (any kind other than "video", MediaPlayer) or hands an https video (kind "video") to the
     * system player.
     * Answers "ok" once playback started or the player opened, "fail" otherwise.
     */
    @LynxMethod
    fun play(url: String?, kind: String?, callback: Callback?) {
        val remote = Uri.parse(url ?: "")
        if (remote.scheme != "https" || remote.host.isNullOrBlank()) {
            callback?.invoke("fail")
            return
        }
        val activity = HostPlugins.activity() ?: run {
            callback?.invoke("fail")
            return
        }
        activity.runOnUiThread {
            releasePlayer()
            var answered = false
            fun once(value: String) {
                if (answered) return
                answered = true
                callback?.invoke(value)
            }
            if (kind == "video") {
                try {
                    activity.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(remote, "video/mp4"))
                    once("ok")
                } catch (_: ActivityNotFoundException) {
                    once("fail")
                }
                return@runOnUiThread
            }
            try {
                val player = MediaPlayer()
                audio = player
                player.setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN).build(),
                )
                player.setDataSource(activity, remote)
                player.setOnPreparedListener {
                    it.start()
                    once("ok")
                }
                player.setOnErrorListener { _, _, _ ->
                    once("fail")
                    true
                }
                player.prepareAsync()
            } catch (_: Exception) {
                once("fail")
            }
        }
    }

    internal companion object {
        private var audio: MediaPlayer? = null

        fun releasePlayer() {
            try { audio?.release() } catch (_: Exception) {}
            audio = null
        }
    }
}
