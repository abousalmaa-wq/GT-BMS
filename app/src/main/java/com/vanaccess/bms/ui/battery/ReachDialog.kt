// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.battery

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.vanaccess.bms.R
import com.vanaccess.bms.data.AppPreferences
import com.vanaccess.bms.reports.RangeEstimator
import com.vanaccess.bms.reports.Reach
import com.vanaccess.bms.text.Bidi
import com.vanaccess.bms.ui.AppDialog
import com.vanaccess.bms.ui.Fmt

/** "Will I make it?": a distance, one way or both, and the answer as it is typed. */
object ReachDialog {
    fun show(ctx: Context, prefs: AppPreferences, range: RangeEstimator.Result?, fullAh: Double, speed: Reach.Speed?, live: Boolean) {
        if (range == null) { AppDialog.info(ctx, ctx.getString(R.string.reach_title), ctx.getString(R.string.range_info_none)); return }
        val dp = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        fun text(t: String, size: Float, color: String, bold: Boolean = false) = TextView(ctx).apply {
            text = t; textSize = size; setTextColor(Color.parseColor(color)); textDirection = Fmt.dir(ctx)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun add(v: android.view.View, top: Int) = box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(top) })

        var back = prefs.reachBack
        var hard = prefs.reachHard
        val field = AppDialog.input(ctx, prefs.reachKm.takeIf { it > 0 }?.let { num(it.toDouble()) } ?: "", ctx.getString(R.string.reach_km),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        box.addView(text(ctx.getString(R.string.reach_km), 13f, "#9BA3B8"))
        add(field, 4)

        val result = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), px(12), px(14), px(12)) }
        fun draw() {
            result.removeAllViews()
            val km = field.text.toString().replace(',', '.').replace('٫', '.').toDoubleOrNull() ?: 0.0
            val a = Reach.check(range, fullAh, speed, km, back, hard)
            if (a == null) { result.background = null; result.addView(text(ctx.getString(R.string.reach_ask), 13f, "#9BA3B8")); return }
            prefs.reachKm = km.toFloat(); prefs.reachBack = back; prefs.reachHard = hard
            val (head, todo, color) = when (a.verdict) {
                Reach.Verdict.EASY -> Triple(R.string.reach_easy, R.string.reach_easy_do, "#43D17A")
                Reach.Verdict.TIGHT -> Triple(R.string.reach_tight, if (a.slower) R.string.reach_tight_do else R.string.reach_tight_do2, "#F5B83D")
                Reach.Verdict.SLOWER -> Triple(R.string.reach_slower, R.string.reach_slower_do, "#F5B83D")
                Reach.Verdict.ONE_WAY -> Triple(R.string.reach_one_way, R.string.reach_one_way_do, "#F5B83D")
                Reach.Verdict.NO -> Triple(R.string.reach_no, if (a.socNeeded != null) R.string.reach_no_do else R.string.reach_no_do2, "#F0544F")
            }
            val c = Color.parseColor(color)
            result.background = GradientDrawable().apply {
                cornerRadius = 14 * dp; setColor((c and 0x00FFFFFF) or 0x1F000000); setStroke(px(1), c) }
            result.addView(text(ctx.getString(head), 17f, color, true))
            result.addView(text(ctx.getString(todo), 13f, "#FFFFFF").apply { setPadding(0, px(2), 0, px(4)) })
            fun row(label: Int, value: String) = result.addView(LabelValueRow(ctx, text(ctx.getString(label), 13f, "#C9CFDD"),
                text(Bidi.value(value), 14f, "#FFFFFF", true)).apply { setPadding(0, px(5), 0, px(5)) })
            if (back) row(R.string.reach_whole, f("%s km", num(a.km)))
            a.kmh?.let { row(if (a.slower) R.string.reach_speed_slow else R.string.reach_speed, f("≈ %.0f km/h", Math.floor(it))) }
            a.hours?.let { row(if (a.verdict == Reach.Verdict.ONE_WAY) R.string.reach_time_there else R.string.reach_time, Fmt.dur(ctx, it * 3600)) }
            a.socEnd?.let { row(if (a.verdict == Reach.Verdict.ONE_WAY) R.string.reach_soc_there else R.string.reach_soc_end, f("≈ %d%%", it)) }
            if (a.verdict != Reach.Verdict.EASY) a.socNeeded?.let { row(R.string.reach_soc_start, f("%d%%", it)) }
            a.socBack?.let { row(R.string.reach_soc_back, f("%d%%", it)) }
            row(R.string.reach_energy, f("%.0f / %.0f Wh", a.needWh, a.haveWh))
        }

        /** Choices side by side, one lit. */
        fun choice(labels: List<Int>, at: Int, pick: (Int) -> Unit): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            fun paint(sel: Int) { for (i in 0 until childCount) (getChildAt(i) as TextView).let { t ->
                t.background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(Color.parseColor(if (i == sel) "#2A6FB8" else "#262A3B")) }
                t.setTextColor(Color.parseColor(if (i == sel) "#FFFFFF" else "#9BA3B8")); t.isSelected = i == sel } }
            labels.forEachIndexed { i, l ->
                addView(text(ctx.getString(l), 14f, "#FFFFFF", true).apply {
                    gravity = Gravity.CENTER; setPadding(px(6), px(10), px(6), px(10)); isClickable = true; isFocusable = true
                    setOnClickListener { pick(i); paint(i); draw() }
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { if (i > 0) marginStart = px(8) })
            }
            paint(at)
        }
        add(choice(listOf(R.string.reach_there, R.string.reach_back), if (back) 1 else 0) { back = it == 1 }, 10)
        add(choice(listOf(R.string.reach_road_usual, R.string.reach_road_hard), if (hard) 1 else 0) { hard = it == 1 }, 8)
        add(result, 12)
        val basis = when (range.basis) {
            RangeEstimator.Basis.USER -> ctx.getString(R.string.range_basis_user)
            RangeEstimator.Basis.LEARNED -> Fmt.str(ctx, R.string.range_basis_learned_km, range.learnedKm)
            RangeEstimator.Basis.DEFAULT -> Fmt.str(ctx, R.string.range_basis_type, ctx.getString(prefs.vehicle.labelRes), RangeEstimator.MIN_LEARN_KM)
        }
        add(text(Fmt.str(ctx, R.string.reach_note, RangeEstimator.RESERVE_PCT, range.whPerKm, basis) +
            (if (speed != null && speed.air >= 0.05) " " + ctx.getString(if (speed.fromTrips) R.string.reach_speed_learned else R.string.reach_speed_kind) else "") +
            (if (!live) "\n⚠ " + ctx.getString(R.string.reach_old) else ""), 12f, "#9BA3B8"), 10)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { draw() }
        })
        draw()
        AppDialog.show(ctx, "🏁 " + ctx.getString(R.string.reach_title), body = box,
            buttons = listOf(AppDialog.Btn(ctx.getString(R.string.btn_close), AppDialog.GREY)))
    }

    private fun f(p: String, vararg a: Any) = String.format(java.util.Locale.US, p, *a)
    private fun num(v: Double) = if (v == Math.floor(v)) f("%.0f", v) else f("%.1f", v)
}
