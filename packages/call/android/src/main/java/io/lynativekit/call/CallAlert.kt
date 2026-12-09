package io.lynativekit.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Alert tones before a call connects:
 * - `incoming`: the system ringtone (a built-in synthesized chime when none is set) and a ringing vibration pattern;
 * - `outgoing`: the standard dual-tone ringback (440 Hz + 480 Hz, 1 s on, 3 s off, repeating);
 * - `off`: stops every tone and vibration at once (answered, declined, cancelled or hung up).
 */
object CallAlert {
    // MediaPlayer delivers hardware routing callbacks on the looper that created it.
    private val alertHandler by lazy {
        Handler(HandlerThread("RtcCallAlert").apply { start() }.looper)
    }
    private var currentMode: String = "off"
    private var mediaPlayer: MediaPlayer? = null
    private var activeVibrator: Vibrator? = null

    fun setMode(context: Context, rawMode: String?) {
        val appCtx = context.applicationContext
        val next = when (rawMode) {
            "incoming", "outgoing" -> rawMode
            else -> "off"
        }
        alertHandler.post {
            if (currentMode == next) return@post
            stopAlert()
            currentMode = next
            when (next) {
                "incoming" -> startIncoming(appCtx)
                "outgoing" -> startOutgoing(appCtx)
            }
        }
    }

    fun stop(context: Context? = null) {
        alertHandler.post {
            currentMode = "off"
            stopAlert()
        }
    }

    private fun stopAlert() {
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) {
            try {
                if (player.isPlaying) player.stop()
            } catch (_: Throwable) {}
            try {
                player.reset()
                player.release()
            } catch (_: Throwable) {}
        }
        val vib = activeVibrator
        activeVibrator = null
        if (vib != null) {
            try {
                vib.cancel()
            } catch (_: Throwable) {}
        }
    }

    private fun startIncoming(context: Context) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val ringerMode = audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        // Vibrate unless the ringer is fully silent.
        if (ringerMode != AudioManager.RINGER_MODE_SILENT) {
            startVibration(context)
        }
        // Play sound only in normal ringer mode (not in vibrate or silent mode).
        if (ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val ringUri = try {
                RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            } catch (_: Throwable) {
                null
            }
            var started = false
            if (ringUri != null) {
                try {
                    mediaPlayer = MediaPlayer().apply {
                        setAudioAttributes(attrs)
                        setDataSource(context, ringUri)
                        isLooping = true
                        setOnPreparedListener { mp ->
                            if (currentMode == "incoming" && mediaPlayer === mp) {
                                try { mp.start() } catch (_: Throwable) {}
                            }
                        }
                        setOnErrorListener { player, _, _ ->
                            if (mediaPlayer === player) playFallbackIncomingTone(context, attrs)
                            true
                        }
                        prepareAsync()
                    }
                    started = true
                } catch (_: Throwable) {
                    stopPlayerOnly()
                }
            }
            if (!started) {
                playFallbackIncomingTone(context, attrs)
            }
        }
    }

    private fun playFallbackIncomingTone(context: Context, attrs: AudioAttributes) {
        if (currentMode != "incoming") return
        stopPlayerOnly()
        try {
            val file = ensureToneFile(context, "rtc_incoming_chime.wav") { buildIncomingChimeWav() }
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(file.absolutePath)
                isLooping = true
                prepare()
                start()
            }
        } catch (_: Throwable) {
            stopPlayerOnly()
        }
    }

    private fun startOutgoing(context: Context) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        try {
            val file = ensureToneFile(context, "rtc_outgoing_ringback.wav") { buildOutgoingRingbackWav() }
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(attrs)
                setDataSource(file.absolutePath)
                isLooping = true
                setVolume(0.55f, 0.55f)
                prepare()
                start()
            }
        } catch (_: Throwable) {
            stopPlayerOnly()
        }
    }

    private fun stopPlayerOnly() {
        val p = mediaPlayer
        mediaPlayer = null
        if (p != null) {
            try { p.release() } catch (_: Throwable) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun startVibration(context: Context) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            activeVibrator = vibrator
            val pattern = longArrayOf(0L, 750L, 950L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val effect = VibrationEffect.createWaveform(pattern, 0)
                val vibAttrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE)
                vibrator.vibrate(effect, vibAttrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(pattern, 0)
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                vibrator.vibrate(effect, audioAttrs)
            } else {
                vibrator.vibrate(pattern, 0)
            }
        } catch (_: Throwable) {}
    }

    private fun ensureToneFile(context: Context, name: String, generator: () -> ByteArray): File {
        val dir = File(context.cacheDir, "rtc_tones").apply { mkdirs() }
        val file = File(dir, name)
        if (!file.exists() || file.length() < 128L) {
            val bytes = generator()
            val tmp = File(dir, "$name.tmp")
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
        }
        return file
    }

    /** Standard dual-tone ringback (16 kHz, 16-bit mono: 440 Hz + 480 Hz for 1.0 s, then 3.0 s of silence). */
    private fun buildOutgoingRingbackWav(): ByteArray {
        val sampleRate = 16000
        val totalSeconds = 4.0
        val activeSamples = sampleRate * 1
        val totalSamples = (sampleRate * totalSeconds).toInt()
        val fadeSamples = (sampleRate * 0.025).toInt()
        val pcm = ShortArray(totalSamples)
        for (i in 0 until activeSamples) {
            val t = i.toDouble() / sampleRate.toDouble()
            val env = when {
                i < fadeSamples -> i.toDouble() / fadeSamples.toDouble()
                i > activeSamples - fadeSamples -> (activeSamples - i).toDouble() / fadeSamples.toDouble()
                else -> 1.0
            }
            val wave = (sin(2.0 * PI * 440.0 * t) + sin(2.0 * PI * 480.0 * t)) * 0.5
            pcm[i] = (wave * env * 12000.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return encodePcm16MonoWav(sampleRate, pcm)
    }

    /** A soft two-note chime, used when the device has no system ringtone. */
    private fun buildIncomingChimeWav(): ByteArray {
        val sampleRate = 16000
        val totalSamples = sampleRate * 3
        val pcm = ShortArray(totalSamples)
        fun addNote(startSec: Double, durSec: Double, f1: Double, f2: Double) {
            val start = (startSec * sampleRate).toInt()
            val count = (durSec * sampleRate).toInt()
            val fade = (0.02 * sampleRate).toInt()
            for (k in 0 until count) {
                val idx = start + k
                if (idx >= totalSamples) break
                val t = k.toDouble() / sampleRate.toDouble()
                val env = when {
                    k < fade -> k.toDouble() / fade.toDouble()
                    else -> (1.0 - k.toDouble() / count.toDouble())
                }
                val sample = (sin(2.0 * PI * f1 * t) * 0.6 + sin(2.0 * PI * f2 * t) * 0.4) * env * 14000.0
                val mixed = pcm[idx].toInt() + sample.toInt()
                pcm[idx] = mixed.coerceIn(-32767, 32767).toShort()
            }
        }
        addNote(0.0, 0.35, 523.25, 659.25)
        addNote(0.38, 0.35, 659.25, 783.99)
        addNote(0.76, 0.55, 783.99, 1046.50)
        return encodePcm16MonoWav(sampleRate, pcm)
    }

    private fun encodePcm16MonoWav(sampleRate: Int, samples: ShortArray): ByteArray {
        val dataBytes = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataBytes)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }
        out.write(header.array())
        val pcmBuf = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) pcmBuf.putShort(s)
        out.write(pcmBuf.array())
        return out.toByteArray()
    }
}
