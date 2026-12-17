// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.reports

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class V23Test {
    private val day = 86_400_000L
    private fun trip(km: Double, whKm: Double, kmh: Double) = Session(1, Session.TYPE_TRIP, 0, 1, "b",
        JSONObject().put("distance_km", km).put("wh", km * whKm).put("avg_speed", kmh).put("max_speed", kmh + 10).put("gap_s", 0))
    private fun range(remain: Double, whKm: Double = 25.0) =
        RangeEstimator.estimate(remain, 30.0, 72.0, 20, 3.6, whKm, null, 0.0)!!

    // ── Will I make it ──

    @Test fun speedLearnedFromTrips() {
        // Wh/km = 10 + 0.01·v²
        val t = listOf(20.0, 25.0, 30.0, 35.0, 40.0, 45.0, 50.0, 30.0).map { trip(5.0, 10 + 0.01 * it * it, it) }
        val s = Reach.speed("emoto", t)!!
        assertTrue(s.fromTrips); assertEquals(34.4, s.refKmh, 0.1)
        assertEquals(1.0, s.factor(s.refKmh), 1e-9)
        assertEquals(0.54, s.air, 0.01)
        assertEquals(s.refKmh * 0.8, s.forFactor(s.factor(s.refKmh * 0.8))!!, 0.01)
    }

    @Test fun speedOfItsKindUntilTripsShowIt() {
        assertEquals(40.0, Reach.speed("emoto", emptyList())!!.refKmh, 0.0)
        val same = List(10) { trip(5.0, 25.0, 30.0) }                // always the same speed: nothing to learn but that speed
        Reach.speed("emoto", same)!!.let { assertFalse(it.fromTrips); assertEquals(30.0, it.refKmh, 0.01); assertTrue(it.air < 0.55) }
        assertNull(Reach.speed("storage", emptyList()))
        assertNull(Reach.speed("wheelchair", emptyList())!!.forFactor(0.8))
    }

    @Test fun verdicts() {
        val s = Reach.Speed(40.0, 0.5, 24.0, true)
        val r = range(30.0)                                          // 27 Ah × 72 V = 1944 Wh = 77.8 km
        fun ask(km: Double, back: Boolean, hard: Boolean = false) = Reach.check(r, 30.0, s, km, back, hard)!!
        ask(30.0, true).let { assertEquals(Reach.Verdict.EASY, it.verdict); assertEquals(60.0, it.km, 0.0); assertEquals(40.0, it.kmh!!, 0.0); assertFalse(it.slower); assertEquals(30, it.socEnd); assertEquals(1.5, it.hours!!, 0.01) }
        ask(36.0, true).let { assertEquals(Reach.Verdict.TIGHT, it.verdict); assertTrue(it.slower); assertTrue(it.kmh!! in 35.0..39.5) }
        // 90 km: 2250 Wh at the usual speed, 1944 to spend
        ask(90.0, false).let { a ->
            assertEquals(Reach.Verdict.SLOWER, a.verdict); assertTrue(a.needWh * s.factor(a.kmh!!) <= a.haveWh); assertNull(a.socNeeded); assertTrue(a.socEnd!! >= 10)
        }
        ask(60.0, true).let { assertEquals(Reach.Verdict.ONE_WAY, it.verdict); assertEquals(1.5, it.hours!!, 0.01); assertNotNull(it.socBack) }
        ask(200.0, false).let { assertEquals(Reach.Verdict.NO, it.verdict); assertNull(it.kmh); assertNull(it.socEnd) }
        assertEquals(Reach.Verdict.EASY, ask(60.0, false).verdict); assertNotEquals(Reach.Verdict.EASY, ask(60.0, false, hard = true).verdict)
        assertNull(Reach.check(r, 30.0, s, 0.0, false, false))
    }

    @Test fun chargeToSetOffWith() {
        val a = Reach.check(range(10.0), 30.0, Reach.Speed(40.0, 0.5, 24.0, true), 50.0, false, false)!!
        assertEquals(Reach.Verdict.NO, a.verdict)
        // 1250 Wh × 1.15 of 2160 Wh = 66.6 %, and the reserve
        assertEquals(77, a.socNeeded)
        // At that charge the answer becomes a comfortable yes
        assertEquals(Reach.Verdict.EASY, Reach.check(range(30.0 * 0.77), 30.0, null, 50.0, false, false)!!.verdict)
    }

    // ── Maintenance ──

    @Test fun maintenanceByKmAndDays() {
        val t0 = 1000 * day
        var b = Maintenance.Book(t0, listOf(Maintenance.Task("chain", everyKm = 300), Maintenance.Task("tires", everyDays = 14), Maintenance.Task("bolts", everyKm = 500, on = false)))
        val trips = (1..10).map { t0 + it * day to 30.0 }
        val now = t0 + 11 * day + 1
        Maintenance.due(b, trips, now).let { assertEquals(listOf("chain", "tires"), it.map { d -> d.task.kind })
            assertEquals(Maintenance.State.DUE, it[0].state); assertEquals(300.0, it[0].km, 1e-9); assertEquals(Maintenance.State.OK, it[1].state); assertEquals(3, it[1].daysLeft) }
        val tell = Maintenance.toTell(Maintenance.due(b, trips, now), now)
        assertEquals(1, tell.size); b = Maintenance.told(b, tell, now)
        assertTrue(Maintenance.toTell(Maintenance.due(b, trips, now + day), now + day).isEmpty())
        assertEquals(1, Maintenance.toTell(Maintenance.due(b, trips, now + 7 * day), now + 7 * day).count { it.task.kind == "chain" })
        b = Maintenance.done(b, Maintenance.Entry(t0 + 8 * day + 5, "chain", note = "oil", cost = 12.5))
        Maintenance.due(b, trips, now).first { it.task.kind == "chain" }.let { assertEquals(60.0, it.km, 1e-9); assertEquals(Maintenance.State.OK, it.state) }
        assertEquals(b, Maintenance.parse(Maintenance.toJson(b)))
        assertNull(Maintenance.parse("{")); assertNull(Maintenance.parse(null))
    }

    @Test fun ownChecksAreToldApart() {
        var b = Maintenance.put(Maintenance.put(Maintenance.defaults("ebike", 0), Maintenance.Task("other", "Mirror", everyDays = 10)), Maintenance.Task("other", "Seat", everyDays = 10))
        b = Maintenance.done(b, Maintenance.Entry(9 * day, "other", "Seat"))
        val due = Maintenance.due(b, emptyList(), 12 * day).filter { it.task.kind == "other" }.associate { it.task.name to it.state }
        assertEquals(Maintenance.State.DUE, due["Mirror"]); assertEquals(Maintenance.State.OK, due["Seat"])
        assertEquals(20, Maintenance.put(b, Maintenance.Task("other", "Seat", everyDays = 20)).tasks.last().everyDays)
    }

    // ── Health ──

    private fun charge(t: Long, from: Int, to: Int, ah: Double, before: Int? = null) = Session(1, Session.TYPE_CHARGE, t - 1000, t, "b",
        JSONObject().put("soc_start", from).put("soc_end", to).put("ah", ah).apply { before?.let { put("soc_before_stop", it) } })

    @Test fun capacityFromCharges() {
        assertEquals(30.0, HealthCurve.ofCharge(charge(0, 20, 80, 18.0))!!, 1e-9)
        assertEquals(30.0, HealthCurve.ofCharge(charge(0, 20, 100, 18.0, before = 80))!!, 1e-9)
        assertNull(HealthCurve.ofCharge(charge(0, 70, 90, 6.0)))
        assertNull(HealthCurve.of(listOf(charge(0, 70, 90, 6.0)), 30.0))
    }

    @Test fun healthFallsWithTime() {
        val t0 = 1_700_000_000_000L
        // 30 Ah new, 10 % of it lost in a year, one odd charge
        val l = (0..24).map { i -> charge(t0 + i * 15 * day, 20, 80, 30.0 * (1 - 0.1 * i * 15 / 365) * 0.6) } + charge(t0 + 100 * day, 20, 80, 14.0)
        val c = HealthCurve.of(l.shuffled(), 30.0)!!
        assertEquals(10.0, c.perYear!!, 0.5); assertEquals(91, c.pct); assertEquals(HealthCurve.Level.GOOD, c.level)
        assertEquals(1.1, c.yearsTo80!!, 0.15); assertTrue(c.months.size in 12..13); assertTrue(c.fromDesign)
        HealthCurve.of(l.take(3), null)!!.let { assertNull(it.perYear); assertFalse(it.fromDesign) }
        assertEquals(HealthCurve.Level.WORN, HealthCurve.of(listOf(charge(t0, 20, 80, 12.0)), 30.0)!!.level)
    }
}
