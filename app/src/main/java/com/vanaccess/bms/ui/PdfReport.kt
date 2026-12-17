// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.vanaccess.bms.R
import com.vanaccess.bms.data.AppPreferences
import com.vanaccess.bms.reports.ChargeStats
import com.vanaccess.bms.reports.Consumption
import com.vanaccess.bms.reports.HealthCurve
import com.vanaccess.bms.reports.ReportStore
import com.vanaccess.bms.reports.Session
import com.vanaccess.bms.text.Bidi
import com.vanaccess.bms.ui.battery.MaintenanceView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The battery's record on paper (A4): health and its curve, use, months, maintenance. For a sale, a
 * warranty or a repairer. No position, no address, no identifier of the battery. Off the main thread.
 */
object PdfReport {
    private const val W = 595; private const val H = 842; private const val M = 42
    private val INK = Color.parseColor("#1B1F2A"); private val SOFT = Color.parseColor("#5A6275")
    private val BLUE = Color.parseColor("#1F5FA8"); private val LINE = Color.parseColor("#D9DEE8")

    private fun f(p: String, vararg a: Any) = String.format(Locale.US, p, *a)

    /** Pages filled from top to bottom. */
    private class Pages(val ctx: Context, val foot: String) {
        val doc = PdfDocument(); val rtl = Fmt.rtl(ctx)
        private var page: PdfDocument.Page? = null; private var n = 0
        var y = 0f; lateinit var c: Canvas
        init { next() }

        fun next() {
            end(); n++
            page = doc.startPage(PdfDocument.PageInfo.Builder(W, H, n).create()); c = page!!.canvas; y = M.toFloat()
        }
        private fun end() {
            val p = page ?: return
            draw("$foot  •  $n", 8.5f, SOFT, at = H - 30f)
            doc.finishPage(p); page = null
        }
        fun room(h: Float) { if (y + h > H - 48) next() }

        private fun paint(size: Float, color: Int, bold: Boolean) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size; this.color = color; typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT }
        private fun layout(t: String, p: TextPaint, w: Int, end: Boolean) = StaticLayout.Builder.obtain(t, 0, t.length, p, w)
            .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
            .setAlignment(if (end) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL).setLineSpacing(2f, 1f).build()

        private fun draw(t: String, size: Float, color: Int, bold: Boolean = false, at: Float) {
            val l = layout(t, paint(size, color, bold), W - 2 * M, false)
            c.save(); c.translate(M.toFloat(), at); l.draw(c); c.restore()
        }
        fun text(t: String, size: Float = 11f, color: Int = INK, bold: Boolean = false, gap: Float = 4f) {
            val l = layout(t, paint(size, color, bold), W - 2 * M, false)
            room(l.height + gap); draw(t, size, color, bold, y); y += l.height + gap
        }
        fun title(t: String) { room(60f); y += 12f; text(t, 13.5f, BLUE, true, 3f); rule() }
        fun rule() { c.drawLine(M.toFloat(), y, (W - M).toFloat(), y, Paint().apply { color = LINE; strokeWidth = 1f }); y += 5f }

        /** Label on the start side, value on the end side. */
        fun row(k: String, v: String) {
            val w = W - 2 * M; val wk = (w * 0.5).toInt(); val wv = w - wk - 8
            val a = layout(k, paint(11f, SOFT, false), wk, false); val b = layout(Bidi.value(v), paint(11f, INK, true), wv, true)
            val h = maxOf(a.height, b.height).toFloat()
            room(h + 8)
            c.save(); c.translate(if (rtl) (W - M - wk).toFloat() else M.toFloat(), y); a.draw(c); c.restore()
            c.save(); c.translate(if (rtl) M.toFloat() else (W - M - wv).toFloat(), y); b.draw(c); c.restore()
            y += h + 7
        }

        /** Months as points joined, 100 % and 80 % marked. */
        fun curve(cu: HealthCurve.Curve) {
            val h = 130f; room(h + 24)
            val x0 = M + 30f; val x1 = W - M - 6f; val y0 = y + 6; val y1 = y + h - 16
            val v = cu.months.map { (it.ah / cu.baseAh * 100).toFloat() }
            val lo = minOf(70f, v.min() - 3); val hi = maxOf(105f, v.max() + 3)
            fun py(p: Float) = y1 - (p - lo) / (hi - lo) * (y1 - y0)
            val t0 = cu.months.first().tMs; val span = (cu.months.last().tMs - t0).coerceAtLeast(1)
            fun px(t: Long) = x0 + 8 + (t - t0).toFloat() / span * (x1 - x0 - 16)
            val grid = Paint().apply { color = LINE; strokeWidth = 1f }
            val small = paint(8f, SOFT, false)
            listOf(100f, 80f).forEach { p -> if (p in lo..hi) { c.drawLine(x0, py(p), x1, py(p), grid); c.drawText("${p.toInt()}%", M.toFloat(), py(p) + 3, small) } }
            val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BLUE; strokeWidth = 2f }
            cu.months.forEachIndexed { i, m ->
                if (i > 0) c.drawLine(px(cu.months[i - 1].tMs), py(v[i - 1]), px(m.tMs), py(v[i]), pen)
                c.drawCircle(px(m.tMs), py(v[i]), 2.8f, pen)
            }
            c.drawText(cu.months.first().key, x0, y1 + 14, small)
            if (cu.months.size > 1) { val k = cu.months.last().key; c.drawText(k, x1 - small.measureText(k), y1 + 14, small) }
            y += h + 8
        }

        fun save(out: File) { end(); try { out.outputStream().use { doc.writeTo(it) } } finally { doc.close() } }
    }

    /** Null when nothing was recorded for this battery. */
    fun make(ctx: Context, battery: String?, name: String, designAh: Double?): File? {
        val store = ReportStore.get(ctx); val prefs = AppPreferences(ctx); val now = System.currentTimeMillis()
        val all = store.list(null, 5000, battery)
        if (all.isEmpty()) return null
        val vehicle = prefs.vehicleOf(battery)
        val trips = all.filter { it.type == Session.TYPE_TRIP }; val charges = all.filter { it.type == Session.TYPE_CHARGE }
        val outs = if (vehicle.mobile) trips else all.filter { it.type == Session.TYPE_TRIP || it.type == Session.TYPE_DISCHARGE }
        fun s(id: Int) = ctx.getString(id)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val p = Pages(ctx, "GT-BMS  •  " + Bidi.ltr(day.format(Date(now))))

        p.text(s(R.string.pdf_title), 20f, INK, true, 2f)
        // A battery without a name goes by its Bluetooth address: an identifier, left out
        val shown = name.takeIf { it != battery && !Regex("(?i).*([0-9a-f]{2}:){5}[0-9a-f]{2}.*").matches(it) } ?: s(R.string.lbl_battery)
        p.text(Bidi.join(shown, s(vehicle.labelRes)), 13f, SOFT, false, 2f)
        p.text(Fmt.str(ctx, R.string.pdf_period, Bidi.ltr(day.format(Date(all.last().startMs))), Bidi.ltr(day.format(Date(now)))), 10.5f, SOFT)

        // Health
        p.title(s(R.string.health_title))
        val last = store.levels(0, battery).lastOrNull()
        val curve = HealthCurve.of(charges, designAh)
        if (curve != null) {
            p.row(s(R.string.hc_now), f("%d%%", curve.pct) + "  •  " + s(HealthText.level(curve.level)))
            p.row(s(R.string.hc_capacity), f("%.1f Ah", curve.baseAh * curve.pct / 100))
        }
        designAh?.let { p.row(s(R.string.pdf_design), f("%.1f Ah", it)) }
        last?.cycles?.takeIf { it > 0 }?.let { p.row(s(R.string.levels_cycles), "$it") }
        curve?.perYear?.let { p.row(s(R.string.hc_per_year), f("%.1f%%", it)) }
        ChargeStats.from(charges.take(50), trips)?.let { st ->
            st.avgDeltaMv?.let { p.row(s(R.string.stats_delta), "$it mV") }
            st.weakCell?.let { p.row(s(R.string.stats_weak_cell), Fmt.str(ctx, R.string.stats_cell_times, it, st.weakCellTimes, st.trips)) }
        }
        if (curve != null && curve.months.size > 1) { p.y += 4; p.curve(curve) }
        p.text(s(when { curve == null -> R.string.hc_none; curve.fromDesign -> R.string.hc_how; else -> R.string.hc_how_first }), 9.5f, SOFT)

        // Use
        val u = Consumption.of(outs, charges, prefs::pricesAt); val cur = prefs.currency
        p.title(s(R.string.pdf_use))
        if (outs.isNotEmpty()) p.row(s(if (vehicle.mobile) R.string.rep_trips else R.string.rep_discharges), "${outs.size}")
        if (u.km > 0) p.row(s(R.string.rep_distance), f("%.1f km", u.km))
        if (u.wh > 0) p.row(s(R.string.rep_energy), f("%.2f kWh", u.wh / 1000))
        u.whPerKm?.let { p.row(s(R.string.rep_consumption), f("%.1f Wh/km", it)) }
        if (u.regenWh >= 0.5) p.row(s(R.string.regen_energy), f("%.0f Wh", u.regenWh))
        if (charges.isNotEmpty()) p.row(s(R.string.rep_charges), "${charges.size}  •  " + f("%.1f Ah", u.chargedAh))
        u.elec?.let { p.row(s(R.string.cost_row), f("%.2f %s", it, cur)) }
        u.saved?.let { p.row(s(R.string.cons_saved), f("%.2f %s", it, cur)) }

        val months = Consumption.months(outs, prefs::pricesAt)
        if (months.size > 1) {
            p.title(s(R.string.cons_months))
            months.take(24).forEach { m -> p.row(Bidi.ltr(m.key), listOfNotNull(if (m.km > 0) f("%.1f km", m.km) else null, f("%.0f Wh", m.wh), if (m.elec > 0) f("%.2f %s", m.elec, cur) else null).joinToString("  •  ")) }
        }

        val log = prefs.maintenance(battery)?.entries.orEmpty()
        if (log.isNotEmpty()) {
            p.title(s(R.string.maint_log))
            log.take(60).forEach { e -> p.row(MaintenanceView.name(ctx, e.kind, e.name) + if (e.note.isBlank()) "" else " — " + e.note,
                day.format(Date(e.tMs)) + if (e.cost > 0) "  •  " + f("%.2f %s", e.cost, cur) else "") }
        }
        p.y += 8; p.text(s(R.string.pdf_note), 9.5f, SOFT)

        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        return File(dir, "GT-BMS-report-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(now)) + ".pdf").also { p.save(it) }
    }
}

/** The curve's verdict in words. */
object HealthText {
    fun level(l: HealthCurve.Level) = when (l) {
        HealthCurve.Level.GOOD -> R.string.hc_good; HealthCurve.Level.NORMAL -> R.string.hc_normal; HealthCurve.Level.CHECK -> R.string.hc_check
        HealthCurve.Level.WORN -> R.string.hc_worn; HealthCurve.Level.UNKNOWN -> R.string.hc_unknown }
    fun todo(l: HealthCurve.Level) = when (l) {
        HealthCurve.Level.GOOD -> R.string.hc_good_do; HealthCurve.Level.NORMAL -> R.string.hc_normal_do; HealthCurve.Level.CHECK -> R.string.hc_check_do
        HealthCurve.Level.WORN -> R.string.hc_worn_do; HealthCurve.Level.UNKNOWN -> R.string.hc_unknown_do }
    fun color(l: HealthCurve.Level) = Color.parseColor(when (l) {
        HealthCurve.Level.GOOD -> "#43D17A"; HealthCurve.Level.NORMAL -> "#4DA3FF"; HealthCurve.Level.CHECK -> "#F5B83D"; HealthCurve.Level.WORN -> "#F0544F"; HealthCurve.Level.UNKNOWN -> "#9BA3B8" })
}
