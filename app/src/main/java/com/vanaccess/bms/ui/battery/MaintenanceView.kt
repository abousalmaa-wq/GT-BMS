// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.battery

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.vanaccess.bms.R
import com.vanaccess.bms.data.AppPreferences
import com.vanaccess.bms.lock.AppLock
import com.vanaccess.bms.reports.Maintenance
import com.vanaccess.bms.reports.Maintenance.State
import com.vanaccess.bms.reports.Maintenance.Task
import com.vanaccess.bms.text.Bidi
import com.vanaccess.bms.ui.AppDialog
import com.vanaccess.bms.ui.Fmt
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Reports, Maintenance: what is due by km or days, one tap when done, and the log of what was done. */
class MaintenanceView(private val act: Activity, private val box: LinearLayout, private val battery: String?, private val trips: List<Pair<Long, Double>>) {
    private val prefs = AppPreferences(act)
    private val dp = act.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private fun s(id: Int) = act.getString(id)
    private fun str(id: Int, vararg a: Any?) = Fmt.str(act, id, *a)
    private fun day(ms: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    private fun book(): Maintenance.Book = prefs.maintenance(battery)
        ?: Maintenance.defaults(prefs.vehicleOf(battery).id, System.currentTimeMillis()).also { prefs.setMaintenance(battery, it) }

    private fun change(f: (Maintenance.Book) -> Maintenance.Book) { prefs.setMaintenance(battery, f(book())); render() }

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(act).apply {
        text = t; textSize = size; setTextColor(color); textDirection = Fmt.dir(act)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun pill(t: String, color: String, click: () -> Unit) = label(t, 13f, Color.WHITE, true).apply {
        gravity = Gravity.CENTER; setPadding(px(16), px(9), px(16), px(9))
        background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(Color.parseColor(color)) }
        isClickable = true; isFocusable = true; setOnClickListener { click() }
    }

    private fun card() = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL; setPadding(px(14), px(12), px(14), px(12))
        background = GradientDrawable().apply { cornerRadius = 16 * dp; setColor(Color.parseColor("#1E2130")) }
        box.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
    }

    fun render() {
        box.removeAllViews()
        val b = book(); val now = System.currentTimeMillis()
        box.addView(label("🔧 " + s(R.string.maint_title), 16f, Color.WHITE, true))
        box.addView(label(s(R.string.maint_intro), 12f, GREY).apply { setPadding(0, px(2), 0, px(10)) })
        Maintenance.due(b, trips, now).forEach { task(it) }
        val off = b.tasks.filter { !it.on || (it.everyKm == 0 && it.everyDays == 0) }
        if (off.isNotEmpty()) box.addView(label(str(R.string.maint_off, off.joinToString("، ".takeIf { Fmt.rtl(act) } ?: ", ") { name(act, it.kind, it.name) }), 12f, Color.parseColor("#4DA3FF")).apply {
            setPadding(0, px(2), 0, px(8)); setOnClickListener {
                AppDialog.show(act, s(R.string.maint_turn_on), items = off.map { name(act, it.kind, it.name) }, onItem = { i -> edit(off[i]) },
                    buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY))) } })
        box.addView(LinearLayout(act).apply {
            addView(pill("+ " + s(R.string.maint_add), "#2A6FB8") { add() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
            addView(pill("✓ " + s(R.string.maint_log_work), "#2E9E5B") { logWork() }, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(2); bottomMargin = px(14) })

        box.addView(label(s(R.string.maint_log), 15f, Color.WHITE, true).apply { setPadding(0, 0, 0, px(6)) })
        if (b.entries.isEmpty()) box.addView(label(s(R.string.maint_log_empty), 13f, GREY))
        val cur = prefs.currency
        b.entries.sumOf { it.cost }.takeIf { it > 0 }?.let { box.addView(label(str(R.string.maint_cost_all, Bidi.ltr(String.format(Locale.US, "%.2f %s", it, cur))), 13f, GREY).apply { setPadding(0, 0, 0, px(6)) }) }
        b.entries.forEach { e ->
            card().apply {
                addView(LinearLayout(act).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(label(name(act, e.kind, e.name), 14f, Color.WHITE, true), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(label(Bidi.ltr(day(e.tMs)), 12f, GREY))
                    addView(label("✕", 15f, RED, true).apply {
                        setPadding(px(14), px(6), px(4), px(6)); contentDescription = s(R.string.btn_delete); setOnClickListener { remove(e) } })
                })
                Bidi.joinAll(listOf(e.note, e.cost.takeIf { it > 0 }?.let { String.format(Locale.US, "%.2f %s", it, cur) })).takeIf { it.isNotBlank() }
                    ?.let { addView(label(it, 13f, LIGHT).apply { setPadding(0, px(2), 0, 0) }) }
            }
        }
    }

    private fun task(d: Maintenance.Due) {
        val color = when (d.state) { State.DUE -> RED; State.SOON -> ORANGE; State.OK -> GREEN }
        card().apply {
            isClickable = true; setOnClickListener { edit(d.task) }
            addView(LinearLayout(act).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label(icon(d.task.kind) + " " + name(act, d.task.kind, d.task.name), 15f, Color.WHITE, true))
                    addView(label(left(d), 13f, color, d.state == State.DUE).apply { setPadding(0, px(2), 0, 0) })
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(10) })
                addView(pill("✓ " + s(R.string.maint_done), if (d.state == State.OK) "#3A3F55" else "#2E9E5B") { done(d.task.kind, d.task.name) })
            })
            addView(com.google.android.material.progressindicator.LinearProgressIndicator(act).apply {
                max = 100; progress = d.pct.coerceIn(0, 100); setIndicatorColor(color); trackColor = Color.parseColor("#2C3044"); trackThickness = px(4); trackCornerRadius = px(2)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) })
            if (d.state == State.DUE) why(d.task.kind)?.let { addView(label(s(it), 12f, LIGHT).apply { setPadding(0, px(6), 0, 0) }) }
            addView(label(d.lastMs?.let { str(R.string.maint_last, Bidi.ltr(day(it))) } ?: s(R.string.maint_never), 11f, GREY).apply { setPadding(0, px(4), 0, 0) })
        }
    }

    /** "In 120 km or 12 days", or how late it is. */
    private fun left(d: Maintenance.Due): String {
        fun days(n: Int) = act.resources.getQuantityString(R.plurals.maint_days, n, n)
        val km = d.kmLeft; val dl = d.daysLeft
        if (d.state == State.DUE) {
            val late = listOfNotNull(km?.takeIf { it <= -1 }?.let { str(R.string.maint_km, -it) }, dl?.takeIf { it < 0 }?.let { days(-it) })
            return s(R.string.maint_due) + if (late.isEmpty()) "" else " " + str(R.string.maint_late, late.joinToString(" " + s(R.string.maint_or) + " "))
        }
        return str(R.string.maint_in, listOfNotNull(km?.let { str(R.string.maint_km, it) }, dl?.let { days(it) }).joinToString(" " + s(R.string.maint_or) + " "))
    }

    // ── Dialogs ──────────────────────────────────────────────────────────────

    private fun num(value: String, hint: Int) = AppDialog.input(act, value, s(hint), InputType.TYPE_CLASS_NUMBER)
    private fun form(vararg rows: Pair<Int?, android.view.View>) = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        rows.forEach { (t, v) ->
            if (t != null) addView(label(s(t), 13f, GREY).apply { setPadding(0, px(8), 0, px(4)) })
            addView(v, LinearLayout.LayoutParams(-1, -2).apply { if (t == null) topMargin = px(8) })
        }
    }

    private fun edit(t: Task) {
        val km = num(t.everyKm.takeIf { it > 0 }?.toString() ?: "", R.string.maint_every_km)
        val days = num(t.everyDays.takeIf { it > 0 }?.toString() ?: "", R.string.maint_every_days)
        AppDialog.show(act, icon(t.kind) + " " + name(act, t.kind, t.name), message = why(t.kind)?.let { s(it) },
            body = form(R.string.maint_every_km to km, R.string.maint_every_days to days, null to label(s(R.string.maint_edit_note), 12f, GREY)), buttons = listOf(
                AppDialog.Btn(s(R.string.btn_save), AppDialog.GREEN) {
                    val k = km.text.toString().toIntOrNull() ?: 0; val d = days.text.toString().toIntOrNull() ?: 0
                    change { Maintenance.put(it, t.copy(everyKm = k, everyDays = d, on = k > 0 || d > 0, toldMs = 0)) } },
                AppDialog.Btn(s(if (t.kind == Maintenance.OTHER) R.string.btn_delete else R.string.maint_stop), AppDialog.RED) {
                    change { b -> if (t.kind == Maintenance.OTHER) b.copy(tasks = b.tasks.filter { it.key != t.key }) else Maintenance.put(b, t.copy(on = false)) } },
                AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
    }

    private fun add() {
        val missing = Maintenance.KINDS.filter { k -> book().tasks.none { it.kind == k } }
        fun own() {
            val n = AppDialog.input(act, "", s(R.string.maint_name), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
            val km = num("", R.string.maint_every_km); val days = num("", R.string.maint_every_days)
            AppDialog.show(act, s(R.string.maint_add), body = form(R.string.maint_name to n, R.string.maint_every_km to km, R.string.maint_every_days to days), buttons = listOf(
                AppDialog.Btn(s(R.string.btn_save), AppDialog.GREEN) {
                    val name = n.text.toString().trim(); val k = km.text.toString().toIntOrNull() ?: 0; val d = days.text.toString().toIntOrNull() ?: 0
                    if (name.isEmpty() || (k <= 0 && d <= 0)) AppDialog.info(act, s(R.string.maint_add), s(R.string.maint_need))
                    else {
                        // Counted from today, not from the day the book was opened
                        val now = System.currentTimeMillis()
                        change { Maintenance.put(it, Task(Maintenance.OTHER, name, k, d)).let { b -> if (b.sinceMs < now - 86_400_000L) Maintenance.done(b, Maintenance.Entry(now, Maintenance.OTHER, name, s(R.string.maint_started))) else b } }
                    } },
                AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
        }
        if (missing.isEmpty()) own() else AppDialog.show(act, s(R.string.maint_add), items = missing.map { icon(it) + " " + name(act, it, "") } + s(R.string.maint_own),
            onItem = { i -> if (i < missing.size) edit(Task(missing[i])) else own() }, buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
    }

    private fun logWork() {
        val t = book().tasks
        val kinds = (Maintenance.KINDS.map { it to "" } + t.filter { it.kind == Maintenance.OTHER }.map { it.kind to it.name })
        AppDialog.show(act, s(R.string.maint_log_work), items = kinds.map { icon(it.first) + " " + name(act, it.first, it.second) } + s(R.string.maint_own), onItem = { i ->
            if (i < kinds.size) done(kinds[i].first, kinds[i].second) else done(Maintenance.OTHER, null) }, buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
    }

    /** [name] null: asked for. */
    private fun done(kind: String, name: String?) {
        var at = System.currentTimeMillis()
        val title = AppDialog.input(act, "", s(R.string.maint_name), InputType.TYPE_CLASS_TEXT)
        val note = AppDialog.input(act, "", s(R.string.maint_note), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        val cost = AppDialog.input(act, "", s(R.string.maint_cost), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val date = pill("📅  " + Bidi.ltr(day(at)), "#262A3B") {}
        date.setOnClickListener {
            val c = Calendar.getInstance().apply { timeInMillis = at }
            DatePickerDialog(act, { _, y, m, d -> at = minOf(Calendar.getInstance().apply { set(y, m, d, 12, 0, 0) }.timeInMillis, System.currentTimeMillis()); date.text = "📅  " + Bidi.ltr(day(at)) },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply { datePicker.maxDate = System.currentTimeMillis() }.show()
        }
        val rows = (if (name == null) listOf<Pair<Int?, android.view.View>>(null to title) else emptyList()) + listOf(null to date, null to note, null to cost)
        AppDialog.show(act, "✓ " + if (name == null) s(R.string.maint_own) else name(act, kind, name), body = form(*rows.toTypedArray()), buttons = listOf(
            AppDialog.Btn(s(R.string.btn_save), AppDialog.GREEN) {
                val n = name ?: title.text.toString().trim().ifEmpty { s(R.string.maint_own) }
                change { Maintenance.done(it, Maintenance.Entry(at, kind, n, note.text.toString().trim(), cost.text.toString().replace(',', '.').replace('٫', '.').toDoubleOrNull() ?: 0.0)) } },
            AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
    }

    private fun remove(e: Maintenance.Entry) = AppDialog.show(act, s(R.string.maint_delete_q), message = Bidi.join(name(act, e.kind, e.name), day(e.tMs)), buttons = listOf(
        AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREEN),
        AppDialog.Btn(s(R.string.btn_delete), AppDialog.RED) { AppLock.guard(act, AppLock.Guard.DELETE) { change { b -> b.copy(entries = b.entries - e) } } }))

    companion object {
        private val GREEN = Color.parseColor("#43D17A"); private val ORANGE = Color.parseColor("#F5B83D"); private val RED = Color.parseColor("#F0544F")
        private val GREY = Color.parseColor("#9BA3B8"); private val LIGHT = Color.parseColor("#C9CFDD")

        fun name(c: Context, kind: String, own: String): String = when (kind) {
            "tires" -> c.getString(R.string.maint_tires); "brakes" -> c.getString(R.string.maint_brakes); "chain" -> c.getString(R.string.maint_chain)
            "bolts" -> c.getString(R.string.maint_bolts); "wiring" -> c.getString(R.string.maint_wiring); "charger" -> c.getString(R.string.maint_charger)
            "service" -> c.getString(R.string.maint_service); else -> own
        }
        private fun icon(kind: String) = when (kind) { "tires" -> "⭕"; "brakes" -> "🛑"; "chain" -> "⛓"; "bolts" -> "🔩"; "wiring" -> "🔌"; "charger" -> "🔋"; else -> "🔧" }
        private fun why(kind: String): Int? = when (kind) {
            "tires" -> R.string.maint_tires_why; "brakes" -> R.string.maint_brakes_why; "chain" -> R.string.maint_chain_why; "bolts" -> R.string.maint_bolts_why
            "wiring" -> R.string.maint_wiring_why; "charger" -> R.string.maint_charger_why; "service" -> R.string.maint_service_why; else -> null
        }
    }
}
