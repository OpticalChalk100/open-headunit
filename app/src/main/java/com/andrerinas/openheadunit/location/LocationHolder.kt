package com.andrerinas.openheadunit.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Process-wide, single source of truth for the device's most recent live GPS location.
 *
 * GPS only. NETWORK_PROVIDER and PASSIVE_PROVIDER are deliberately excluded: on a unit
 * whose phone is acting as a WiFi hotspot, those providers return the phone's location
 * (e.g. a Poco connected previously) rather than this unit's own GPS fix, and there is no
 * way to tell which phone a network fix came from. Keeping GPS-only means the location
 * shown and forwarded is always this head unit's real satellite fix, never a cached fix
 * from a previously connected phone.
 *
 * Kept as a plain object (not tied to AppComponent) so it can be consulted from
 * short-lived receivers and from the locked-boot automation gate without touching
 * credential-encrypted preferences.
 */
object LocationHolder {

    /** Fixes older than this are treated as "no live location". */
    const val MAX_AGE_MS = 10 * 60 * 1000L

    @Volatile
    private var lastFix: Location? = null

    private fun isGpsSource(location: Location): Boolean {
        val provider = location.provider ?: return true
        return provider != LocationManager.NETWORK_PROVIDER &&
            provider != LocationManager.PASSIVE_PROVIDER &&
            provider != "fused"
    }

    private fun isNewerFix(candidate: Location, previous: Location): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            val candNanos = candidate.elapsedRealtimeNanos
            val prevNanos = previous.elapsedRealtimeNanos
            if (candNanos > 0L && prevNanos > 0L) {
                return candNanos >= prevNanos
            }
        }
        return candidate.time >= previous.time
    }

    private fun isWithinMaxAge(location: Location, maxAgeMs: Long): Boolean {
        if (maxAgeMs <= 0L) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && location.elapsedRealtimeNanos > 0L) {
            val monotonicAgeMs = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
            if (monotonicAgeMs >= 0L) {
                return monotonicAgeMs <= maxAgeMs
            }
        }
        // <= rather than in 0..: system clocks on these units routinely lag GPS time, which makes
        // a live fix look future-dated. A negative age means clock skew, not staleness.
        return System.currentTimeMillis() - location.time <= maxAgeMs
    }

    /** Feed a fresh GPS fix. Keeps the newest by monotonic clock/timestamp. Network/passive/fused are ignored. */
    @Synchronized
    fun update(location: Location?) {
        if (location == null) return
        if (location.latitude == 0.0 && location.longitude == 0.0) return
        if (!isGpsSource(location)) return
        val previous = lastFix
        if (previous == null || isNewerFix(location, previous)) {
            lastFix = location
        }
    }

    /** Drops any cached fix so a previously connected phone's location cannot leak into the next session. */
    @Synchronized
    fun clear() {
        lastFix = null
    }

    private fun pickNewest(vararg candidates: Location?): Location? {
        var best: Location? = null
        for (candidate in candidates) {
            if (candidate == null) continue
            if (best == null || isNewerFix(candidate, best)) {
                best = candidate
            }
        }
        return best
    }

    /**
     * The freshest GPS fix within [maxAgeMs], or null if none / too stale.
     * GPS only - never falls back to network or passive providers, so this can never
     * return another phone's location.
     */
    fun currentLocation(context: Context? = null, maxAgeMs: Long = MAX_AGE_MS): Location? {
        val cached = synchronized(this) { lastFix }?.takeIf { isGpsSource(it) }
        val newest = pickNewest(
            cached,
            context?.let { bestEffortFix(it, listOf(LocationManager.GPS_PROVIDER)) }
        ) ?: return null
        return newest.takeIf { isWithinMaxAge(it, maxAgeMs) }
    }

    /**
     * The freshest fix from this head unit's own GPS chip (or an explicit external/mock GPS),
     * within [maxAgeMs] - the only kind of fix that may be forwarded to the phone as the car's
     * LOCATION sensor. Network, passive, and fused fixes are rejected so a phone's hotspot
     * location is never forwarded back as the head unit's position.
     */
    fun currentGpsFix(context: Context, maxAgeMs: Long = MAX_AGE_MS): Location? {
        val cached = synchronized(this) { lastFix }?.takeIf { isGpsSource(it) }
        val newest = pickNewest(
            cached,
            bestEffortFix(context, listOf(LocationManager.GPS_PROVIDER))
        ) ?: return null
        return newest.takeIf { isWithinMaxAge(it, maxAgeMs) }
    }

    /**
     * The freshest GPS fix for geofence containment tests, IGNORING age. GPS only - a parked
     * head unit's last known satellite position is still where it is, and a network fix from a
     * previously connected phone must never be used here.
     */
    fun geofenceFix(context: Context): Location? {
        val cached = synchronized(this) { lastFix }?.takeIf { isGpsSource(it) }
        return pickNewest(
            cached,
            bestEffortFix(context, listOf(LocationManager.GPS_PROVIDER))
        )
    }

    /**
     * A best-effort one-shot fix straight from the OS (getLastKnownLocation), used
     * by the automation gate before any connection exists. Returns null if no
     * permission / provider / cached fix is available.
     */
    @SuppressLint("MissingPermission")
    fun bestEffortDeviceFix(context: Context): Location? = bestEffortFix(
        context,
        listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
    )

    @SuppressLint("MissingPermission")
    private fun bestEffortFix(context: Context, providers: List<String>): Location? {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (p in providers) {
                val loc = try { lm.getLastKnownLocation(p) } catch (e: Exception) { null }
                    ?.takeIf { it.latitude != 0.0 || it.longitude != 0.0 }
                if (loc != null && (best == null || isNewerFix(loc, best))) {
                    best = loc
                }
            }
            best
        } catch (e: Exception) {
            null
        }
    }
}
