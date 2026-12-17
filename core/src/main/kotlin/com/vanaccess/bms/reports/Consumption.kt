// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.reports

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Consumption over a period: distance, energy, what it cost, and what the same distance would
 * have cost with fuel. Each report is costed at the prices of its own day (PriceBook), so a new
 * price never rewrites the past. Shared by the phone and the computer.
 */
object Consumption {

    data class Sum(
        val trips: Int,
        val km: Double,
        val wh: Double,
        /** Only over trips with both a distance and whole energy. */
        val whPerKm: Double?,
        val regenWh: Double,
        val charges: Int,
        val chargedAh: Double,
        val chargedWh: Double,
        /** Null when no trip of the period has an energy price. */
        val elec: Double?,
        /** Null when no trip of the period has fuel prices, or there is no distance. */
        val fuel: Double?,
        val litres: Double?,
        val offlineCount: Int = 0,
        val offlineAh: Double = 0.0,
        val offlineWh: Double = 0.0,
        val gpsElec: Double? = null,
    ) {
        val saved: Double? get() = if (elec != null && fuel != null) fuel - elec else null
        /** The distance the recovered energy gives back, at the period's own consumption. */
        val regenKm: Double? get() = whPerKm?.takeIf { it > 0 && regenWh > 0 }?.let { regenWh / it }
        val perKm: Double? get() {
            val e = gpsElec ?: elec
            return if (e != null && km > 0) e / km else null
        }
    }

    data class Month(val key: String, val km: Double, val wh: Double, val elec: Double, val fuel: Double)

    /** Reports that started within the last [days] days before [now]; 1 = today since 00:00; 0 = all. */
    fun within(all: List<Session>, days: Int, now: Long): List<Session> = when {
        days <= 0 -> all
        days == 1 -> all.filter { it.startMs >= DayReport.dayStart(now) }
        else -> all.filter { it.startMs >= now - days * 86_400_000L }
    }

    fun of(trips: List<Session>, charges: List<Session>, prices: (Long) -> Prices): Sum {
        val km = trips.sumOf { it.d("distance_km") }
        val wh = trips.sumOf { it.d("wh") }
        val offline = trips.filter { it.b("offline") }
        val normal = trips.filter { !it.b("offline") }
        val whole = normal.filter { it.d("distance_km") > 0 && !it.b("energy_partial") }
        val wholeKm = whole.sumOf { it.d("distance_km") }
        val priced = trips.map { it to prices(it.startMs) }
        val elec = if (priced.any { it.second.hasEnergy })
            priced.sumOf { (t, p) -> if (p.hasEnergy) EnergyCost.cost(t.d("wh"), p.kwh) else 0.0 } else null
        val normalPriced = normal.map { it to prices(it.startMs) }
        val gpsElec = if (normalPriced.any { it.second.hasEnergy })
            normalPriced.sumOf { (t, p) -> if (p.hasEnergy) EnergyCost.cost(t.d("wh"), p.kwh) else 0.0 } else null
        val withFuel = priced.filter { it.second.hasFuel }
        val fuel = if (withFuel.isNotEmpty() && km > 0)
            withFuel.sumOf { (t, p) -> EnergyCost.fuel(t.d("distance_km"), p.l100, p.fuel) } else null
        val litres = if (fuel != null) withFuel.sumOf { (t, p) -> t.d("distance_km") * p.l100 / 100 } else null
        return Sum(
            trips = normal.size, km = km, wh = wh,
            whPerKm = if (wholeKm > 0) whole.sumOf { it.d("wh") } / wholeKm else null,
            regenWh = trips.sumOf { it.d("regen_wh") },
            charges = charges.size, chargedAh = charges.sumOf { it.d("ah") }, chargedWh = charges.sumOf { it.d("wh") },
            elec = elec, fuel = fuel, litres = litres,
            offlineCount = offline.size,
            offlineAh = offline.sumOf { it.d("ah") },
            offlineWh = offline.sumOf { it.d("wh") },
            gpsElec = gpsElec,
        )
    }

    /** Month by month (yyyy-MM, newest first), each trip at its own day's prices. */
    fun months(trips: List<Session>, prices: (Long) -> Prices): List<Month> {
        val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
        return trips.groupBy { fmt.format(Date(it.startMs)) }.toSortedMap(compareByDescending { it }).map { (m, l) ->
            val pr = l.map { it to prices(it.startMs) }
            Month(m, l.sumOf { it.d("distance_km") }, l.sumOf { it.d("wh") },
                pr.sumOf { (t, p) -> if (p.hasEnergy) EnergyCost.cost(t.d("wh"), p.kwh) else 0.0 },
                pr.sumOf { (t, p) -> if (p.hasFuel) EnergyCost.fuel(t.d("distance_km"), p.l100, p.fuel) else 0.0 })
        }
    }

    data class IdleBms(
        val hours: Double,
        val pct: Double,
        val ah: Double,
        val wh: Double,
        val cost: Double?,
    )

    /** Estimated BMS self-consumption at rest (2.5% per 24h) over the period (days == 1 -> since 00:00). */
    fun idleBms(
        allSessions: List<Session>,
        days: Int,
        now: Long,
        fullAh: Double,
        avgV: Double,
        price: Prices,
        ratePctPer24h: Double = 2.5,
    ): IdleBms {
        val firstMs = allSessions.minOfOrNull { it.startMs } ?: return IdleBms(0.0, 0.0, 0.0, 0.0, null)
        val spanStart = when {
            days == 1 -> maxOf(DayReport.dayStart(now), firstMs)
            days > 0 -> maxOf(now - days * 86_400_000L, firstMs)
            else -> firstMs
        }
        val spanMs = (now - spanStart).coerceAtLeast(0L)
        val activeMs = allSessions
            .filter { !it.b("offline") && it.type != Session.TYPE_STANDBY && it.endMs > spanStart && it.startMs < now }
            .sumOf { (minOf(it.endMs, now) - maxOf(it.startMs, spanStart)).coerceAtLeast(0L) }
            .coerceAtMost(spanMs)
        val hours = (spanMs - activeMs) / 3_600_000.0
        val pct = ratePctPer24h * (hours / 24.0)
        val ah = if (fullAh > 0.0) fullAh * pct / 100.0 else 0.0
        val wh = if (avgV > 0.0) ah * avgV else 0.0
        val cost = if (price.hasEnergy && wh > 0.0) EnergyCost.cost(wh, price.kwh) else null
        return IdleBms(hours, pct, ah, wh, cost)
    }
}