// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.reports

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The battery's capacity over its life, from its own charges: a long charge that put A amp-hours in
 * while the level rose by P % says the whole battery holds about A / P × 100. One charge is a rough
 * measure, so each month shows the middle one of its charges.
 */
object HealthCurve {
    /** A shorter charge says too little: 1 % of error on 10 % is 10 % of capacity. */
    const val MIN_RISE = 40

    data class Month(val key: String, val tMs: Long, val ah: Double, val charges: Int)
    enum class Level { UNKNOWN, GOOD, NORMAL, CHECK, WORN }

    data class Curve(
        val months: List<Month>,
        /** 100 %: the design capacity, else the first month measured. */
        val baseAh: Double,
        val fromDesign: Boolean,
        /** Now, % of [baseAh]. */
        val pct: Int,
        /** Lost per year, points of %; null = too short a time to say (never negative). */
        val perYear: Double?,
        /** Years until 80 % at this pace; null = unknown, or more than 20. */
        val yearsTo80: Double?,
        val level: Level,
    )

    /** Capacity one charge points to; null when it cannot say. */
    fun ofCharge(s: Session): Double? {
        if (s.type != Session.TYPE_CHARGE) return null
        // The BMS may jump to 100 % when the charge stops: the level counted before that is the real one
        val end = if (s.data.has("soc_before_stop")) s.i("soc_before_stop") else s.i("soc_end")
        val rise = end - s.i("soc_start")
        val ah = s.d("ah")
        return if (rise >= MIN_RISE && ah > 0) ah / rise * 100 else null
    }

    private fun median(l: List<Double>): Double = l.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    fun of(charges: List<Session>, designAh: Double?): Curve? {
        val design = designAh?.takeIf { it > 0 }
        val raw = charges.mapNotNull { s -> ofCharge(s)?.let { s.endMs to it } }
        if (raw.isEmpty()) return null
        val mid = design ?: median(raw.map { it.second })
        val pts = raw.filter { it.second in mid * 0.4..mid * 1.3 }.sortedBy { it.first }
        if (pts.isEmpty()) return null
        val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
        val months = pts.groupBy { fmt.format(Date(it.first)) }.map { (k, l) -> Month(k, l.map { it.first }.average().toLong(), median(l.map { it.second }), l.size) }
        val base = design ?: months.first().ah
        val now = median(pts.takeLast(5).map { it.second })
        val pct = Math.round(now / base * 100).toInt()
        // The middle slope of all pairs (Theil–Sen): a few odd charges do not bend it
        val days = (pts.last().first - pts.first().first) / 86_400_000.0
        val slope = if (pts.size >= 6 && days >= 90) pts.takeLast(150).let { p ->
            val s = ArrayList<Double>()
            for (i in p.indices) for (j in i + 1 until p.size) {
                val d = (p[j].first - p[i].first) / 86_400_000.0
                if (d >= 14) s += (p[j].second - p[i].second) / d
            }
            if (s.isEmpty()) null else median(s)
        } else null
        val perYear = slope?.let { maxOf(0.0, -it * 365 / base * 100) }
        val to80 = perYear?.takeIf { it > 0.2 && pct > 80 }?.let { (pct - 80) / it }?.takeIf { it <= 20 }
        // Against its own first month only a fall says something
        val level = when {
            pct < 70 -> Level.WORN; pct < 80 -> Level.CHECK; pct < 90 -> Level.NORMAL
            design == null && months.size < 2 -> Level.UNKNOWN
            else -> Level.GOOD
        }
        return Curve(months, base, design != null, pct, perYear, to80, level)
    }
}
