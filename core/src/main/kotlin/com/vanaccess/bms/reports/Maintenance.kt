// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.reports

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/**
 * The vehicle's maintenance: what to check every so many km or days, and a log of what was done.
 * Distances are those of the recorded trips. The intervals are usual ones to start from, all
 * changeable: the vehicle's own booklet comes first.
 */
object Maintenance {
    /** [kind] is a known check ([KINDS]) or "other", named by [name]. 0 = not by km / not by days. */
    data class Task(val kind: String, val name: String = "", val everyKm: Int = 0, val everyDays: Int = 0, val on: Boolean = true, val toldMs: Long = 0) {
        val key get() = if (kind == OTHER) "$OTHER:$name" else kind
    }

    data class Entry(val tMs: Long, val kind: String, val name: String = "", val note: String = "", val cost: Double = 0.0) {
        val key get() = if (kind == OTHER) "$OTHER:$name" else kind
    }

    /** [sinceMs]: when the log began; a check never done counts from there. */
    data class Book(val sinceMs: Long, val tasks: List<Task>, val entries: List<Entry> = emptyList())

    const val OTHER = "other"
    val KINDS = listOf("tires", "brakes", "chain", "bolts", "wiring", "charger", "service")

    fun defaults(vehicle: String?, now: Long): Book = Book(now, when (vehicle) {
        "ebike" -> listOf(Task("tires", everyDays = 14), Task("chain", everyKm = 300, everyDays = 60), Task("brakes", everyKm = 500, everyDays = 90),
            Task("bolts", everyKm = 500, everyDays = 90), Task("wiring", everyDays = 180), Task("service", everyKm = 2000, everyDays = 365))
        "escooter" -> listOf(Task("tires", everyDays = 14), Task("brakes", everyKm = 300, everyDays = 60), Task("bolts", everyKm = 300, everyDays = 60),
            Task("wiring", everyDays = 180), Task("service", everyKm = 1500, everyDays = 365))
        "emoto" -> listOf(Task("tires", everyDays = 14), Task("brakes", everyKm = 1000, everyDays = 90), Task("bolts", everyKm = 1500, everyDays = 180),
            Task("wiring", everyDays = 180), Task("service", everyKm = 5000, everyDays = 365))
        "ecar" -> listOf(Task("tires", everyDays = 30), Task("brakes", everyKm = 10000, everyDays = 365), Task("wiring", everyDays = 365), Task("service", everyKm = 15000, everyDays = 365))
        "etrike" -> listOf(Task("tires", everyDays = 14), Task("chain", everyKm = 500, everyDays = 90), Task("brakes", everyKm = 500, everyDays = 90),
            Task("bolts", everyKm = 1000, everyDays = 180), Task("wiring", everyDays = 180), Task("service", everyKm = 3000, everyDays = 365))
        "wheelchair" -> listOf(Task("tires", everyDays = 30), Task("brakes", everyDays = 60), Task("bolts", everyDays = 90), Task("wiring", everyDays = 180), Task("service", everyDays = 365))
        "eboat" -> listOf(Task("wiring", everyDays = 60), Task("bolts", everyDays = 90), Task("service", everyDays = 365))
        else -> listOf(Task("wiring", everyDays = 180), Task("charger", everyDays = 365))
    })

    enum class State { OK, SOON, DUE }
    data class Due(val task: Task, val state: State, val km: Double, val days: Int, val lastMs: Long?, val pct: Int) {
        /** What is left before it is due (negative = late); null when that interval is not used. */
        val kmLeft: Double? get() = if (task.everyKm > 0) task.everyKm - km else null
        val daysLeft: Int? get() = if (task.everyDays > 0) task.everyDays - days else null
    }

    /** [trips]: (start, km). Most pressing first. */
    fun due(b: Book, trips: List<Pair<Long, Double>>, now: Long): List<Due> = b.tasks.filter { it.on && (it.everyKm > 0 || it.everyDays > 0) }.map { t ->
        val last = b.entries.filter { it.key == t.key && it.tMs <= now }.maxOfOrNull { it.tMs }
        val from = last ?: b.sinceMs
        val km = trips.sumOf { (s, d) -> if (s in from..now) d else 0.0 }
        val days = max(0L, (now - from) / DAY).toInt()
        val pct = max(if (t.everyKm > 0) km / t.everyKm else 0.0, if (t.everyDays > 0) days.toDouble() / t.everyDays else 0.0) * 100
        Due(t, if (pct >= 100) State.DUE else if (pct >= 80) State.SOON else State.OK, km, days, last, pct.toInt())
    }.sortedByDescending { it.pct }

    /** Due and not said in the last week. */
    fun toTell(due: List<Due>, now: Long) = due.filter { it.state == State.DUE && now - it.task.toldMs >= 7 * DAY }

    fun told(b: Book, tasks: List<Due>, now: Long): Book {
        val keys = tasks.map { it.task.key }.toSet()
        return b.copy(tasks = b.tasks.map { if (it.key in keys) it.copy(toldMs = now) else it })
    }

    /** Done: the count starts again, and it may be told again when next due. */
    fun done(b: Book, e: Entry) = b.copy(entries = (b.entries + e).sortedByDescending { it.tMs },
        tasks = b.tasks.map { if (it.key == e.key) it.copy(toldMs = 0) else it })

    /** The task added, or changed when there is one of that key. */
    fun put(b: Book, t: Task) = b.copy(tasks = if (b.tasks.any { it.key == t.key }) b.tasks.map { if (it.key == t.key) t else it } else b.tasks + t)

    fun toJson(b: Book): String = JSONObject().put("since", b.sinceMs)
        .put("tasks", JSONArray().apply { b.tasks.forEach { put(JSONObject().put("k", it.kind).put("n", it.name).put("km", it.everyKm).put("d", it.everyDays).put("on", it.on).put("told", it.toldMs)) } })
        .put("log", JSONArray().apply { b.entries.forEach { put(JSONObject().put("t", it.tMs).put("k", it.kind).put("n", it.name).put("x", it.note).put("c", it.cost)) } })
        .toString()

    fun parse(s: String?): Book? = if (s.isNullOrBlank()) null else runCatching {
        val o = JSONObject(s); val t = o.getJSONArray("tasks"); val l = o.getJSONArray("log")
        Book(o.getLong("since"),
            (0 until t.length()).map { t.getJSONObject(it).let { j -> Task(j.getString("k"), j.optString("n"), j.optInt("km"), j.optInt("d"), j.optBoolean("on", true), j.optLong("told")) } },
            (0 until l.length()).map { l.getJSONObject(it).let { j -> Entry(j.getLong("t"), j.getString("k"), j.optString("n"), j.optString("x"), j.optDouble("c", 0.0)) } })
    }.getOrNull()

    private const val DAY = 86_400_000L
}
