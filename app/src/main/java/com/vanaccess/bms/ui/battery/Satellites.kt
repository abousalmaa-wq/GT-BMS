// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.battery

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationListenerCompat
import com.vanaccess.bms.ui.GpsNotice

/**
 * The satellites, for the speed tile while the Live screen is in front. It keeps GPS awake then, so
 * a trip that starts has its position at once; leaving the screen frees it. Trips use their own
 * listener (LocationTracker): nothing here touches them.
 */
class Satellites(private val ctx: Context, private val onChange: () -> Unit) {
    enum class State { /** Not listening now. */ IDLE, /** Location switched off. */ OFF, NO_PERMISSION, SEARCHING, FIXED }

    var state = State.IDLE; private set
    /** In use for the position, and in view. */
    var used = 0; private set
    var seen = 0; private set
    var accuracyM: Float? = null; private set

    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val main = Handler(Looper.getMainLooper())
    private var on = false
    private var fixAt = 0L

    private val status = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(s: GnssStatus) {
            val n = s.satelliteCount
            refresh((0 until n).count { s.usedInFix(it) }, n)
        }
    }
    private val fix = object : LocationListenerCompat {
        override fun onLocationChanged(l: Location) { fixAt = SystemClock.elapsedRealtime(); accuracyM = if (l.hasAccuracy()) l.accuracy else null; refresh(used, seen) }
        override fun onProviderDisabled(provider: String) { fixAt = 0L; refresh(0, 0) }
        override fun onProviderEnabled(provider: String) { refresh(0, 0) }
    }

    private fun refresh(u: Int, n: Int) {
        val s = when (GpsNotice.problem(ctx)) {
            GpsNotice.Problem.OFF -> State.OFF
            GpsNotice.Problem.PERMISSION -> State.NO_PERMISSION
            null -> if (!on) State.IDLE else if (fixAt > 0 && SystemClock.elapsedRealtime() - fixAt < 6000) State.FIXED else State.SEARCHING
        }
        if (s == state && u == used && n == seen) return
        state = s; used = u; seen = n
        onChange()
    }

    /** [want]: the screen is in front and the battery is here, not charging. Called again at every reading. */
    @SuppressLint("MissingPermission")
    fun watch(want: Boolean) {
        if (want && !on && GpsNotice.problem(ctx) == null) runCatching {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, fix, Looper.getMainLooper())
            lm.registerGnssStatusCallback(status, main)
            on = true
        } else if (!want && on) stop()
        refresh(if (on) used else 0, if (on) seen else 0)
    }

    fun stop() {
        if (!on) return
        on = false; fixAt = 0L; accuracyM = null
        runCatching { lm.removeUpdates(fix) }
        runCatching { lm.unregisterGnssStatusCallback(status) }
    }
}
