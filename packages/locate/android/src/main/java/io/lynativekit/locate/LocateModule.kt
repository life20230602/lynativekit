package io.lynativekit.locate

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import io.lynativekit.core.HostPlugins

/**
 * Module `HostLocate` (`module.locate`): one foreground position fix from the Android framework
 * (`LocationManager`, GPS provider). No Google Play services, no third-party location SDK, no network,
 * no background location. Same JS contract as iOS `LocateModule.swift`.
 *
 * The permission prompt goes through [HostPlugins.launchForResult], so the host does not forward
 * `onRequestPermissionsResult` by hand.
 */
class LocateModule(context: Context) : LynxModule(context) {
    private val app: Context get() = mContext.applicationContext

    /** "granted", "notDetermined" or "denied" (only Settings can change it). */
    @LynxMethod
    fun permissionState(callback: Callback?) {
        callback?.invoke(state(app))
    }

    /** Shows the system prompt (fine + coarse) and calls back with the state afterwards. */
    @LynxMethod
    fun requestPermission(callback: Callback?) {
        if (granted(app) || HostPlugins.activity() == null) {
            callback?.invoke(state(app))
            return
        }
        val first: Boolean
        synchronized(waiters) {
            if (callback != null) waiters += callback
            first = !prompting
            prompting = true
        }
        if (!first) return
        markAsked(app)
        HostPlugins.launchForResult(
            ActivityResultContracts.RequestMultiplePermissions(),
            LOCATION,
            onUnavailable = { onPermissionResult(app) },
        ) { onPermissionResult(app) }
    }

    /**
     * One fix: a JSON string `{"lat","lng","accuracy","time"}` (WGS-84, metres, epoch ms), or an error string:
     * "denied" (no precise grant), "disabled" (GPS provider off), "timeout" (no fix within [timeoutMs]) or "fail".
     * A GPS fix from the last two minutes is answered directly.
     */
    @SuppressLint("MissingPermission")
    @LynxMethod
    fun current(timeoutMs: Double, callback: Callback?) {
        val reply: (String) -> Unit = { value -> callback?.invoke(value) }
        if (!granted(app)) { reply("denied"); return }
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: run { reply("fail"); return }
        val provider = LocationManager.GPS_PROVIDER
        val enabled = try { manager.isProviderEnabled(provider) } catch (_: Exception) { false }
        if (!enabled) { reply("disabled"); return }
        try {
            manager.getLastKnownLocation(provider)?.let { last ->
                val ageMs = (SystemClock.elapsedRealtimeNanos() - last.elapsedRealtimeNanos) / 1_000_000
                if (LocateRules.fresh(ageMs)) {
                    reply(LocateRules.fixJson(last.latitude, last.longitude, last.accuracy.toDouble(), last.time))
                    return
                }
            }
        } catch (_: Exception) {
        }
        val main = Handler(Looper.getMainLooper())
        var done = false
        lateinit var listener: LocationListener
        val timeout = Runnable {
            if (done) return@Runnable
            done = true
            try { manager.removeUpdates(listener) } catch (_: Exception) {}
            reply("timeout")
        }
        listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (done) return
                done = true
                main.removeCallbacks(timeout)
                try { manager.removeUpdates(this) } catch (_: Exception) {}
                reply(LocateRules.fixJson(location.latitude, location.longitude, location.accuracy.toDouble(), location.time))
            }

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        main.post {
            try {
                manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
                main.postDelayed(timeout, LocateRules.timeout(timeoutMs))
            } catch (_: Exception) {
                if (!done) { done = true; reply("fail") }
            }
        }
    }

    /** Opens this app's details page in the system Settings. Calls back "ok" or "fail". */
    @LynxMethod
    fun openSettings(callback: Callback?) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", app.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            callback?.invoke("ok")
        } catch (_: Exception) {
            callback?.invoke("fail")
        }
    }

    companion object {
        private const val PREFS = "lynativekit_locate"
        private const val ASKED = "asked_location"
        private val LOCATION = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        private val waiters = mutableListOf<Callback>()
        private var prompting = false

        /**
         * Only a precise grant counts: fixes come from the GPS provider, which needs ACCESS_FINE_LOCATION, and an
         * approximate (1–3 km) position is not a usable fix.
         */
        private fun granted(context: Context) =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        private fun asked(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ASKED, false)

        private fun markAsked(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ASKED, true).apply()
        }

        /**
         * Android cannot tell "never asked" from "don't ask again" by itself, so the first request is remembered;
         * after that a missing rationale means only Settings can change it.
         */
        @JvmStatic
        fun state(context: Context): String {
            val activity = HostPlugins.activity()
            val rationale = activity?.let { ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.ACCESS_FINE_LOCATION) } ?: false
            return LocateRules.state(granted(context), asked(context), rationale)
        }

        /** Answers every pending [requestPermission] with the current state (prompt closed, or the host page went away). */
        @JvmStatic
        fun onPermissionResult(context: Context) {
            val pending = synchronized(waiters) {
                prompting = false
                waiters.toList().also { waiters.clear() }
            }
            if (pending.isEmpty()) return
            val value = state(context)
            pending.forEach { it.invoke(value) }
        }
    }
}

/** The parts of [LocateModule] that do not touch Android, kept apart for JVM unit tests. */
object LocateRules {
    /** A last-known fix this young (ms) is answered directly. */
    const val FRESH_MS = 120_000L
    const val DEFAULT_TIMEOUT_MS = 15_000L

    fun fresh(ageMs: Long): Boolean = ageMs in 0..FRESH_MS

    fun timeout(ms: Double): Long = if (ms.isNaN() || ms <= 0) DEFAULT_TIMEOUT_MS else ms.toLong().coerceIn(1_000L, 60_000L)

    fun state(granted: Boolean, asked: Boolean, rationale: Boolean): String = when {
        granted -> "granted"
        !asked -> "notDetermined"
        rationale -> "notDetermined"
        else -> "denied"
    }

    fun fixJson(lat: Double, lng: Double, accuracy: Double, time: Long): String =
        "{\"lat\":${num(lat)},\"lng\":${num(lng)},\"accuracy\":${num(accuracy)},\"time\":$time}"

    private fun num(v: Double): String = if (v.isNaN() || v.isInfinite()) "null" else v.toString()
}
