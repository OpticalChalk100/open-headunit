package com.andrerinas.openheadunit.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.PermissionChecker
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.contract.LocationUpdateIntent
import com.andrerinas.openheadunit.utils.AppLog

class GpsLocation constructor(private val context: Context): LocationListener {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val settings by lazy { App.provide(context).settings }
    private var requested: Boolean = false
    private val handler = Handler(Looper.getMainLooper())
    private val speedVolume = SpeedVolume(context)

    // Only ever set from onLocationChanged, so a resend can never mislabel a network/passive
    // fallback fix as this head unit's real GPS.
    private var lastGpsFix: Location? = null

    // Taken from the monotonic clock rather than Location.time, because a resend deliberately
    // bumps that field and would otherwise keep declaring itself fresh.
    private var lastGpsFixAtMs: Long = 0L

    // Last monotonic timestamp a raw GPS_PROVIDER fix arrived (used to gate API 31+ FUSED_PROVIDER fallback).
    private var lastSatelliteFixAtMs: Long = 0L

    // When the subscription was made, so the first fix can be reported with how long it took.
    private var subscribedAtMs: Long = 0L

    private var staleFixReported = false

    private val fusedListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!requested || (location.latitude == 0.0 && location.longitude == 0.0)) {
                return
            }
            if (!location.hasAccuracy() || location.accuracy > FUSED_MAX_ACCURACY_METERS) {
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (lastSatelliteFixAtMs != 0L && now - lastSatelliteFixAtMs < FUSED_FALLBACK_AFTER_MS) {
                return
            }
            val promoted = Location(location).apply {
                provider = LocationManager.GPS_PROVIDER
            }
            publishFix(promoted, fromSatellite = false)
        }

        override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    // Android Auto is reported to prefer the car's GPS but fall back to the phone's own once the
    // car's signal looks interrupted, so a head unit that stops emitting looks like a head unit
    // with no GPS. The subscription below asks for fixes on time alone, which keeps a parked unit
    // emitting, but not every chip obliges - resend the last real fix on a timer as a backstop, the
    // way a real GPS chip keeps outputting NMEA sentences whether or not the car moves.
    //
    // A resend only ever stands in for a beat the chip actually missed: while real fixes arrive on
    // schedule it does nothing, so it duplicates nothing. And it stops once the last real fix is
    // older than RESEND_MAX_AGE_MS - without that bound a GPS that genuinely dies mid-drive
    // (tunnel, garage, antenna knocked loose) would be indistinguishable from a parked car forever,
    // and Android Auto would stay pinned to the last position instead of falling back to the
    // phone. A wrong position while moving is worse than the stall this resend exists to prevent.
    private val periodicResend = object : Runnable {
        override fun run() {
            val fix = lastGpsFix
            if (fix != null && settings.useGpsForNavigation) {
                val ageMs = SystemClock.elapsedRealtime() - lastGpsFixAtMs
                if (ageMs > RESEND_MAX_AGE_MS) {
                    if (!staleFixReported) {
                        staleFixReported = true
                        AppLog.i("GpsLocation: no GPS fix for ${ageMs / 1000}s, stopping resend so the phone can fall back to its own location")
                    }
                } else if (ageMs >= RESEND_INTERVAL_MS) {
                    // Refresh only the outgoing copy. Advancing lastGpsFixAtMs here would let
                    // repeated resends keep a dead GPS fix alive beyond the stale-fix cutoff.
                    val refreshed = Location(fix).apply {
                        time = System.currentTimeMillis()
                        // Both the monotonic clock and Location's setter were added in API 17.
                        // API 16 still resends with wall time; lack of nanos must not disable it.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                        }
                    }
                    context.sendBroadcast(LocationUpdateIntent(refreshed).setPackage(context.packageName))
                }
                // ageMs < RESEND_INTERVAL_MS: a real fix just went out; nothing to stand in for.
            }
            handler.postDelayed(this, RESEND_INTERVAL_MS)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (requested) {
            return
        }
        AppLog.i("Request location updates")
        val hasFine = PermissionChecker.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PermissionChecker.PERMISSION_GRANTED
        val gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        val fusedAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            locationManager.allProviders.contains(LocationManager.FUSED_PROVIDER) &&
            locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER)

        if (hasFine && (gpsEnabled || fusedAvailable)) {
            if (gpsEnabled) {
                // No minDistance: Android ANDs the time and distance gates, so any non-zero distance
                // stops a stationary head unit after its very first fix. Asking on time alone is what
                // a real head unit does, and it costs nothing extra - the chip is already running.
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, UPDATE_INTERVAL_MS, 0f, this
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && fusedAvailable) {
                try {
                    locationManager.requestLocationUpdates(
                        LocationManager.FUSED_PROVIDER, UPDATE_INTERVAL_MS, 0f, fusedListener
                    )
                } catch (e: Exception) {
                    AppLog.w("GpsLocation: failed to request FUSED_PROVIDER updates: ${e.message}")
                }
            }

            requested = true
            subscribedAtMs = SystemClock.elapsedRealtime()

            val lastGps = if (gpsEnabled) locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null
            val lastFused = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && fusedAvailable) {
                try {
                    locationManager.getLastKnownLocation(LocationManager.FUSED_PROVIDER)
                        ?.takeIf { it.hasAccuracy() && it.accuracy <= FUSED_MAX_ACCURACY_METERS }
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val seed = listOfNotNull(lastGps, lastFused)
                .filter { it.latitude != 0.0 || it.longitude != 0.0 }
                .maxByOrNull { it.time }
            AppLog.i("Last known location: ${seed?.toString() ?: "Unknown"}")
            if (seed != null) {
                val ageMs = (System.currentTimeMillis() - seed.time).coerceAtLeast(0L)
                if (ageMs <= INITIAL_LAST_KNOWN_MAX_AGE_MS) {
                    val normalizedSeed = Location(seed).apply {
                        provider = LocationManager.GPS_PROVIDER
                        time = System.currentTimeMillis()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                        }
                    }
                    lastGpsFix = normalizedSeed
                    lastGpsFixAtMs = subscribedAtMs - ageMs.coerceAtMost(RESEND_MAX_AGE_MS - RESEND_INTERVAL_MS)
                    LocationHolder.update(normalizedSeed)
                    context.sendBroadcast(LocationUpdateIntent(normalizedSeed).setPackage(context.packageName))
                }
            }

            handler.postDelayed(periodicResend, RESEND_INTERVAL_MS)
        } else {
            AppLog.i("GpsLocation: not requesting updates, ACCESS_FINE_LOCATION granted=$hasFine GPS_PROVIDER enabled=$gpsEnabled fusedAvailable=$fusedAvailable")
        }
    }

    override fun onLocationChanged(location: Location) {
        // A callback dispatched before removeUpdates() took effect must not repopulate state a
        // stop() just cleared - the next start() would inherit a fix from the previous session.
        if (!requested || (location.latitude == 0.0 && location.longitude == 0.0)) {
            return
        }
        publishFix(location, fromSatellite = true)
    }

    private fun publishFix(location: Location, fromSatellite: Boolean) {
        // Once per subscription, and carrying no position: without it a head unit whose antenna is
        // not connected is indistinguishable from a working one in a log. It passes every gate in
        // start() - the provider exists and is enabled - and then simply never locks, so the only
        // other evidence is the absence of lines that were never going to appear. How long the
        // lock took separates a healthy chip from one that is barely hearing the satellites.
        // lastGpsFix is the flag: it is null exactly between start() and the first fix.
        if (lastGpsFix == null) {
            AppLog.i("GpsLocation: first fix after ${(SystemClock.elapsedRealtime() - subscribedAtMs) / 1000}s (satellite=$fromSatellite)")
        }
        // Cadence only, never a position: this is what lets a parked verbose log show whether the
        // chip honours a time-only subscription (and so whether the resend backstop is needed).
        if (AppLog.LOG_VERBOSE) {
            AppLog.v("GpsLocation: fix received (satellite=$fromSatellite)")
        }
        val now = SystemClock.elapsedRealtime()
        lastGpsFix = location
        lastGpsFixAtMs = now
        if (fromSatellite) {
            lastSatelliteFixAtMs = now
        }
        // Reset here rather than in the resend's fresh branch: on a healthy chip that branch never
        // runs, and the flag left latched would silence the stale line for every outage after the
        // first one in a session.
        staleFixReported = false
        LocationHolder.update(location)
        context.sendBroadcast(LocationUpdateIntent(location).setPackage(context.packageName))
        // Real fixes only: a resend repeats an old speed, and the volume should follow the car.
        speedVolume.onFix(location)
    }

    override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {
        AppLog.i("$provider: $status")
    }

    override fun onProviderEnabled(provider: String) {
        AppLog.i(provider)
    }

    override fun onProviderDisabled(provider: String) {
        AppLog.i(provider)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        AppLog.i("Remove location updates")
        requested = false
        // Every field start() depends on goes back to its initial value, so a re-armed instance
        // cannot resend a fix acquired during the previous connection.
        lastGpsFix = null
        lastGpsFixAtMs = 0L
        lastSatelliteFixAtMs = 0L
        subscribedAtMs = 0L
        staleFixReported = false
        speedVolume.reset()
        locationManager.removeUpdates(this)
        try {
            locationManager.removeUpdates(fusedListener)
        } catch (_: Exception) {
        }
        handler.removeCallbacks(periodicResend)
    }

    private companion object {
        const val UPDATE_INTERVAL_MS = 1000L
        const val RESEND_INTERVAL_MS = 1000L

        /** How stale the last real fix may be before a resend stops standing in for it. */
        const val RESEND_MAX_AGE_MS = 120_000L

        /** Accept FUSED_PROVIDER (API 31+) fixes when raw GPS hasn't fixed recently and accuracy is GNSS-grade. */
        const val FUSED_FALLBACK_AFTER_MS = 10_000L
        const val FUSED_MAX_ACCURACY_METERS = 50f

        /** Maximum age of OS lastKnownLocation used to warm-start LocationHolder on connect. */
        const val INITIAL_LAST_KNOWN_MAX_AGE_MS = 5 * 60_000L
    }
}
