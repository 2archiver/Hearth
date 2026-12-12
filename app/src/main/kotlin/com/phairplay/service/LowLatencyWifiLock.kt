package com.phairplay.service

import android.content.Context
import android.net.wifi.WifiManager
import com.phairplay.diagnostics.ActivityLog
import com.phairplay.diagnostics.Severity
import com.phairplay.util.Logger

/**
 * LowLatencyWifiLock — keeps the TV's Wi-Fi out of power-save while something is being cast (4.0).
 *
 * WHY: with Wi-Fi power-save on, the radio sleeps between beacons and delivers packets in bursts,
 * which shows up as uneven frame arrival and extra delay in mirroring. Android 10 (API 29, this
 * app's minSdk) added WIFI_MODE_FULL_LOW_LATENCY for exactly this case. The platform only honours
 * it while the app is in the foreground with the screen on, which is when Hearth shows a cast.
 * On Ethernet it has no effect.
 *
 * HOW: [acquire] when an AirPlay session connects, [release] when it ends or the service stops.
 * Both are idempotent and never throw: a TV that refuses the lock simply streams as before.
 */
internal class LowLatencyWifiLock(private val context: Context) {
    private var lock: WifiManager.WifiLock? = null

    @Synchronized
    fun acquire() {
        if (lock?.isHeld == true) return
        runCatching {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return
            val created = lock ?: wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, TAG).also {
                it.setReferenceCounted(false)
                lock = it
            }
            created.acquire()
            Logger.d("Wi-Fi low-latency lock held for the cast")
        }.onFailure { error ->
            Logger.w("Wi-Fi low-latency lock unavailable (${error.javaClass.simpleName})")
            ActivityLog.record(
                Severity.DEBUG, "network",
                "Wi-Fi low-latency mode unavailable; streaming continues normally",
                details = error.javaClass.simpleName,
            )
        }
    }

    @Synchronized
    fun release() {
        val held = lock ?: return
        runCatching { if (held.isHeld) held.release() }
            .onFailure { Logger.w("Wi-Fi low-latency lock release failed (${it.javaClass.simpleName})") }
    }

    private companion object {
        const val TAG = "Hearth:low-latency-cast"
    }
}
