// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.reports

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * "Will I make it?": is the charge enough for a distance, one way or there and back, and which
 * speed makes it so. Works on the usable energy of [RangeEstimator] (the reserve is already kept back).
 *
 * Consumption against speed: part of it is the same at any speed (rolling, electronics), the rest
 * is air and grows with the square of the speed. The share of air comes from this vehicle's own
 * trips when they were ridden at different enough speeds, else from its kind.
 */
object Reach {
    /** Asked to be left over, beyond the reserve, before calling a trip comfortable. */
    const val MARGIN = 1.15
    /** Climbs, head wind, passengers: extra consumption when the person says the road is hard. */
    const val HARD = 1.25

    enum class Verdict {
        /** Enough, with a margin. */ EASY,
        /** Enough, with little left beyond the reserve. */ TIGHT,
        /** Only at a lower speed than usual. */ SLOWER,
        /** There, but not back without charging. */ ONE_WAY,
        /** Not enough. */ NO
    }

    /** Average speed [refKmh] goes with the usual consumption; [air] = share of it due to air there. */
    data class Speed(val refKmh: Double, val air: Double, val minKmh: Double, val fromTrips: Boolean) {
        fun factor(kmh: Double) = 1 - air + air * (kmh / refKmh) * (kmh / refKmh)
        /** The speed whose consumption is [f] times the usual; null when it would be slower than is of any use. */
        fun forFactor(f: Double): Double? {
            if (air < 0.05) return null
            val x = (f - (1 - air)) / air
            return if (x <= 0) null else (refKmh * sqrt(x)).takeIf { it >= minKmh }
        }
    }

    private data class Kind(val kmh: Double, val air: Double)
    private fun kind(vehicle: String?) = when (vehicle) {
        "ebike" -> Kind(20.0, 0.50); "escooter" -> Kind(20.0, 0.45); "emoto" -> Kind(40.0, 0.55)
        "ecar" -> Kind(60.0, 0.45); "etrike" -> Kind(25.0, 0.40); "wheelchair" -> Kind(5.0, 0.0)
        "eboat" -> Kind(10.0, 0.80); else -> null
    }

    /** [trips] newest first; null for what does not travel. */
    fun speed(vehicle: String?, trips: List<Session>): Speed? {
        val k = kind(vehicle) ?: return null
        val t = trips.filter { it.type == Session.TYPE_TRIP && it.d("distance_km") >= 1.0 && it.d("wh") > 0 &&
            it.d("avg_speed") > 2 && TripLearn.energyComplete(it) }.take(60)
        val km = t.sumOf { it.d("distance_km") }
        if (km < 5) return Speed(k.kmh, k.air, k.kmh * 0.6, false)
        val ref = t.sumOf { it.d("avg_speed") * it.d("distance_km") } / km
        fit(t, km)?.let { (a, b) ->
            return Speed(ref, (b * ref * ref / (a + b * ref * ref)).coerceIn(0.10, 0.80), ref * 0.6, true)
        }
        // Its usual speed is known, the rest is that of its kind: less air when slower
        val drag = k.air * (ref / k.kmh) * (ref / k.kmh)
        return Speed(ref, if (k.air == 0.0) 0.0 else (drag / (1 - k.air + drag)).coerceIn(0.05, 0.80), ref * 0.6, false)
    }

    /** Wh/km = a + b·v² over the trips, weighted by distance; null when they do not show it. */
    private fun fit(t: List<Session>, km: Double): Pair<Double, Double>? {
        if (t.size < 6 || km < 20) return null
        val v = t.map { it.d("avg_speed") }.sorted()
        if (v[v.size * 9 / 10] - v[v.size / 10] < 6) return null
        val x = t.map { it.d("avg_speed") * it.d("avg_speed") }; val y = t.map { it.d("wh") / it.d("distance_km") }
        val w = t.map { it.d("distance_km") / km }
        val mx = x.indices.sumOf { w[it] * x[it] }; val my = y.indices.sumOf { w[it] * y[it] }
        val sxx = x.indices.sumOf { w[it] * (x[it] - mx) * (x[it] - mx) }
        val syy = y.indices.sumOf { w[it] * (y[it] - my) * (y[it] - my) }
        val sxy = x.indices.sumOf { w[it] * (x[it] - mx) * (y[it] - my) }
        if (sxx <= 0 || syy <= 0) return null
        val b = sxy / sxx; val a = my - b * mx
        // Speed has to explain a fair part of the difference, or stops and hills are being read as speed
        return if (a > 0 && b > 0 && sxy * sxy / (sxx * syy) >= 0.3) a to b else null
    }

    data class Answer(
        val verdict: Verdict,
        /** The whole way, both directions when coming back. */
        val km: Double,
        val needWh: Double,
        val haveWh: Double,
        /** Charge left on arrival (at the end of the whole way) at the advised speed, %. */
        val socEnd: Int?,
        /** Average speed to keep; null = nothing to say about speed. */
        val kmh: Double?,
        /** The advised speed is lower than the usual one. */
        val slower: Boolean,
        /** Charge to set off with at the usual speed, with the margin, %; null = not even a full battery. */
        val socNeeded: Int?,
        /** [Verdict.ONE_WAY]: charge to leave the destination with, %. */
        val socBack: Int?,
        val hours: Double?,
    )

    /**
     * @param r this battery's range now   @param oneWayKm distance to the destination
     * @param fullAh full capacity, for the percentages (0 = unknown)
     */
    fun check(r: RangeEstimator.Result, fullAh: Double, speed: Speed?, oneWayKm: Double, back: Boolean, hard: Boolean): Answer? {
        if (oneWayKm <= 0 || r.whPerKm <= 0) return null
        val km = if (back) oneWayKm * 2 else oneWayKm
        val whKm = r.whPerKm * if (hard) HARD else 1.0
        val need = km * whKm
        val ratio = r.usableWh / need
        fun slow(margin: Double) = speed?.forFactor(min(1.0, ratio / margin))
        val fullWh = fullAh * r.nominalV * r.tempFactor
        fun soc(wh: Double): Int? = if (fullWh <= 0) null else
            Math.ceil(wh * MARGIN / fullWh * 100 + RangeEstimator.RESERVE_PCT).toInt().takeIf { it <= 100 }
        val (verdict, kmh) = when {
            ratio >= MARGIN -> Verdict.EASY to speed?.refKmh
            // A lower speed gives the margin back, or at least part of it
            ratio >= 1 -> Verdict.TIGHT to (slow(MARGIN) ?: speed?.minKmh?.takeIf { speed.air >= 0.05 })
            slow(1.03) != null -> Verdict.SLOWER to slow(1.03)
            back && ratio * 2 >= 1 -> Verdict.ONE_WAY to speed?.refKmh
            else -> Verdict.NO to null
        }
        val f = if (kmh != null && speed != null) speed.factor(kmh) else 1.0
        val used = (if (verdict == Verdict.ONE_WAY) need / 2 else need) * f
        val left = if (fullWh <= 0) null else ((r.remainAh * r.nominalV * r.tempFactor - used) / fullWh * 100).let { max(0.0, it).toInt() }
        val ridden = if (verdict == Verdict.ONE_WAY) km / 2 else km
        return Answer(verdict, km, need, r.usableWh, if (verdict == Verdict.NO) null else left, kmh,
            slower = kmh != null && speed != null && kmh < speed.refKmh - 0.5,
            socNeeded = soc(need), socBack = if (verdict == Verdict.ONE_WAY) soc(need / 2) else null,
            hours = kmh?.takeIf { it > 0 }?.let { ridden / it })
    }
}
