package com.multiphone.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import org.json.JSONObject

/** GPS + network location, pushed to clients that sent location.start. */
@Suppress("DEPRECATION")
class LocationStreamer(private val ctx: Context) {

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    @Volatile private var last: Location? = null
    private var active = false
    private var intervalMs = 1000L

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            last = loc
            val msg = toJson(loc).put("type", "location").toString()
            for (c in Hub.clients) if (c.wantsLocation) c.sendText(msg)
        }

        // Required on API < 29 (default methods only exist from API 29/30).
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    fun toJson(l: Location): JSONObject = jsonOf(
        "lat" to l.latitude,
        "lon" to l.longitude,
        "alt" to (if (l.hasAltitude()) l.altitude else null),
        "speed" to (if (l.hasSpeed()) l.speed.toDouble() else null),
        "bearing" to (if (l.hasBearing()) l.bearing.toDouble() else null),
        "accuracy" to (if (l.hasAccuracy()) l.accuracy.toDouble() else null),
        "provider" to l.provider,
        "utcMs" to l.time
    )

    @SuppressLint("MissingPermission")
    fun lastFix(): JSONObject {
        if (!ctx.has(Manifest.permission.ACCESS_FINE_LOCATION) && !ctx.has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            throw PermissionDenied(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        var best = last
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (_: Exception) {
            }
        }
        return best?.let { toJson(it) } ?: JSONObject()
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(interval: Long) {
        ctx.need(Manifest.permission.ACCESS_FINE_LOCATION)
        val newInterval = interval.coerceAtLeast(200L)
        if (active) {
            if (newInterval >= intervalMs) {
                // keep existing registration (already at least as fast); push last fix to new client
                last?.let { listener.onLocationChanged(it) }
                return
            }
            lm.removeUpdates(listener)
        }
        intervalMs = newInterval
        val looper = Looper.getMainLooper()
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, intervalMs, 0f, listener, looper)
            } catch (_: Exception) {
            }
        }
        active = true
        try { lastFix().takeIf { it.has("lat") }?.let { Hub.broadcastTo({ c -> c.wantsLocation }, it.put("type", "location")) } } catch (_: Exception) {}
    }

    @Synchronized
    fun stopIfUnused() {
        if (active && Hub.clients.none { it.wantsLocation }) {
            lm.removeUpdates(listener)
            active = false
        }
    }

    @Synchronized
    fun shutdown() {
        if (active) {
            lm.removeUpdates(listener)
            active = false
        }
    }
}
