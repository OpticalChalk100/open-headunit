package com.andrerinas.openheadunit.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import androidx.core.content.PermissionChecker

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

    /** Feed a fresh GPS fix. Keeps the newest by timestamp. Non-GPS providers are ignored. */
    fun update(location: Location?) {
        if (location == null) return
        if (location.latitude == 0.0 && location.longitude == 0.0) return
        if (location.provider != LocationManager.GPS_PROVIDER) return
        val previous = lastFix
        if (previous == null || location.time >= previous.time) {
            lastFix = location
        }
    }

    /** Drops any cached fix so a previously connected phone's location cannot leak into the next session. */
    fun clear() {
        lastFix = null
    }

    /**
     * The freshest GPS fix within [maxAgeMs], or null if none / too stale.
     * GPS only - never falls back to network or passive providers, so this can never
     * return another phone's location.
     */
    fun currentLocation(context: Context? = null, maxAgeMs: Long = MAX_AGE_MS): Location? {
        val newest = listOfNotNull(
            lastFix,
            context?.let { bestEffortFix(it, listOf(LocationManager.GPS_PROVIDER)) }
        ).maxByOrNull { it.time } ?: return null
        val age = System.currentTimeMillis() - newest.time
        return if (age in 0..maxAgeMs) newest else newest.takeIf { maxAgeMs <= 0 }
    }

    /**
     * The freshest fix from this head unit's own GPS chip, within [maxAgeMs] - the only kind of
     * fix that may be forwarded to the phone as the car's LOCATION sensor. A network- or
     * passive-derived position must never travel under that label: on a unit whose GPS never
     * locks it is often derived from the very hotspot or P2P group we created. Returns null when
     * the GPS has produced nothing recent, which is the correct answer - the phone then keeps
     * using its own location.
     */
    fun currentGpsFix(context: Context, maxAgeMs: Long = MAX_AGE_MS): Location? {
        val newest = listOfNotNull(
            lastFix?.takeIf { it.provider == LocationManager.GPS_PROVIDER },
            bestEffortFix(context, listOf(LocationManager.GPS_PROVIDER))
        ).maxByOrNull { it.time } ?: return null
        // <= rather than in 0..: system clocks on these units routinely lag GPS time, which makes
        // a live fix look future-dated. A negative age means clock skew, not staleness.
        return newest.takeIf { System.currentTimeMillis() - newest.time <= maxAgeMs }
    }

    /**
     * The freshest GPS fix for geofence containment tests, IGNORING age. GPS only - a parked
     * head unit's last known satellite position is still where it is, and a network fix from a
     * previously connected phone must never be used here.
     */
    fun geofenceFix(context: Context): Location? {
        val newest = listOfNotNull(
            lastFix,
            bestEffortFix(context, listOf(LocationManager.GPS_PROVIDER))
        ).maxByOrNull { it.time } ?: return null
        return newest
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
        if (PermissionChecker.checkSelfPermission(
                context, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PermissionChecker.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            providers.mapNotNull { p ->
                try { lm.getLastKnownLocation(p) } catch (e: Exception) { null }
            }.maxByOrNull { it.time }
        } catch (e: Exception) {
            null
        }
    }
}
