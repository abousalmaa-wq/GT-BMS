// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.settings

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.vanaccess.bms.R
import com.vanaccess.bms.data.AutoBackup
import com.vanaccess.bms.data.Vault
import com.vanaccess.bms.lock.AppLock
import com.vanaccess.bms.lock.AppLock.Guard
import com.vanaccess.bms.lock.LockPad
import com.vanaccess.bms.text.Bidi
import com.vanaccess.bms.ui.AppDialog
import com.vanaccess.bms.ui.Fmt
import kotlin.concurrent.thread

/** Settings, Backup: the automatic encrypted backups, how many there are, and each of them. */
class AutoBackupUi(private val f: Fragment, private val boxOf: () -> LinearLayout?, private val pickFolder: () -> Unit, private val confirmRestore: (ByteArray) -> Unit) {
    private val ctx get() = f.requireContext()
    private val dp get() = f.resources.displayMetrics.density
    private var busy = false

    private fun s(id: Int) = f.getString(id)
    private fun guard(g: Guard, action: () -> Unit) = AppLock.guard(f.activity, g) { if (boxOf() != null) action() }

    /** Work off the main thread, then back on it, if the screen is still there. */
    private fun <T> work(job: () -> T, done: (Result<T>) -> Unit) = thread {
        val r = runCatching(job)
        f.activity?.runOnUiThread { if (f.isAdded && boxOf() != null) done(r) }
    }

    private fun label(t: String, size: Float, color: String, bold: Boolean = false) = TextView(ctx).apply {
        text = t; textSize = size; setTextColor(Color.parseColor(color)); textDirection = Fmt.dir(ctx)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun size(b: Long) = String.format(java.util.Locale.US, if (b < 1_000_000) "%.0f KB" else "%.1f MB", if (b < 1_000_000) b / 1000.0 else b / 1e6)
    private fun date(ms: Long) = java.text.SimpleDateFormat("yyyy-MM-dd  HH:mm", java.util.Locale.US).format(java.util.Date(ms))
    private fun every(d: Int) = s(when (d) { 1 -> R.string.ab_day; 7 -> R.string.ab_week; 30 -> R.string.ab_month; else -> R.string.ab_by_hand })
    private fun keep(n: Int) = if (n == 0) s(R.string.ab_keep_all) else f.resources.getQuantityString(R.plurals.ab_keep, n, n)

    fun render() {
        val box = boxOf() ?: return
        val app = ctx.applicationContext
        if (!AutoBackup.ready(app)) { draw(box, emptyList(), null); return }
        if (box.childCount == 0) draw(box, null, null)
        work({ AutoBackup.list(app) }) { r -> boxOf()?.let { draw(it, r.getOrNull() ?: emptyList(), r.exceptionOrNull()?.message) } }
    }

    private fun draw(box: LinearLayout, items: List<AutoBackup.Item>?, listError: String?) {
        box.removeAllViews()
        fun text(t: String, size: Float, color: String, bold: Boolean = false, top: Int = 4) =
            box.addView(label(t, size, color, bold).apply { setPadding(0, (top * dp).toInt(), 0, 0) })
        fun button(t: String, parent: LinearLayout = box, on: Boolean = true, click: () -> Unit) = parent.addView(MaterialButton(ctx).apply {
            text = t; isEnabled = on; setOnClickListener { click() } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * dp).toInt() })

        text(s(R.string.ab_title), 16f, "#FFFFFF", true, 0)
        if (!AutoBackup.ready(ctx)) {
            text(s(R.string.ab_intro), 12f, "#9BA3B8")
            button(s(R.string.ab_turn_on)) { guard(Guard.DATA) { password { runNow() } } }
            return
        }
        // How many there are, and whether all is well
        val last = AutoBackup.lastMs(ctx)
        val err = listError ?: AutoBackup.lastError(ctx)
        when {
            items == null -> text("…", 14f, "#9BA3B8")
            err != null -> text("⚠ " + f.getString(R.string.ab_failed, err), 13f, "#F0544F", true)
            items.isEmpty() -> text(s(R.string.ab_none), 14f, "#F5B83D", true)
            else -> text("✓ " + Bidi.join(f.resources.getQuantityString(R.plurals.ab_count, items.size, items.size), size(items.sumOf { it.size })), 14f, "#43D17A", true)
        }
        if (last > 0) text(f.getString(R.string.ab_last, Bidi.ltr(date(last))), 12f, "#9BA3B8", top = 2)

        button(if (busy) s(R.string.ab_working) else s(R.string.ab_now), on = !busy) { guard(Guard.DATA) { runNow() } }
        button(f.getString(R.string.ab_every, every(AutoBackup.everyDays(ctx)))) {
            AppDialog.show(ctx, s(R.string.ab_every_title), items = AutoBackup.DAYS.map { every(it) }, checked = AutoBackup.DAYS.indexOf(AutoBackup.everyDays(ctx)),
                onItem = { i -> guard(Guard.DATA) { AutoBackup.setEveryDays(ctx, AutoBackup.DAYS[i]); render() } })
        }
        button(f.getString(R.string.ab_keeps, keep(AutoBackup.keep(ctx)))) {
            AppDialog.show(ctx, s(R.string.ab_keep_title), message = s(R.string.ab_keep_msg), items = AutoBackup.KEEP.map { keep(it) }, checked = AutoBackup.KEEP.indexOf(AutoBackup.keep(ctx)),
                onItem = { i -> guard(Guard.DATA) { AutoBackup.setKeep(ctx, AutoBackup.KEEP[i]); render() } })
        }
        button(f.getString(R.string.ab_place, AutoBackup.folderName(ctx)?.let { Bidi.part(it) } ?: s(R.string.ab_in_app))) { choosePlace() }
        if (AutoBackup.folder(ctx) == null) text("⚠ " + s(R.string.ab_in_app_note), 12f, "#F5B83D", top = 6)

        if (!items.isNullOrEmpty()) {
            text(s(R.string.ab_saved), 14f, "#FFFFFF", true, 14)
            items.forEach { row(box, it) }
            if (items.size > 1) button(s(R.string.ab_delete_all)) { askDelete(items) }
        }
        box.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(0, (12 * dp).toInt(), 0, 0)
            fun link(t: Int, click: () -> Unit) = addView(label(s(t), 13f, "#4DA3FF", true).apply {
                setPadding(0, (8 * dp).toInt(), (20 * dp).toInt(), (8 * dp).toInt()); isClickable = true; isFocusable = true; setOnClickListener { click() } })
            link(R.string.ab_change_password) { guard(Guard.DATA) { password { render() } } }
            link(R.string.ab_turn_off) {
                AppDialog.show(ctx, s(R.string.ab_off_q), message = s(R.string.ab_off_msg), buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREEN),
                    AppDialog.Btn(s(R.string.ab_turn_off), AppDialog.RED) { guard(Guard.DATA) { AutoBackup.off(ctx); render() } }))
            }
        })
    }

    /** One backup: when, how large, restore, delete. */
    private fun row(box: LinearLayout, i: AutoBackup.Item) {
        val line = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 12 * dp; setColor(Color.parseColor("#262A3B")) }
        }
        line.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(Bidi.ltr(date(i.tMs)), 14f, "#FFFFFF", true)); addView(label(Bidi.ltr(size(i.size)), 12f, "#9BA3B8"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun act(t: Int, color: String, click: () -> Unit) = line.addView(label(s(t), 13f, color, true).apply {
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt()); isClickable = true; isFocusable = true; setOnClickListener { click() } })
        act(R.string.backup_full_import, "#4DA3FF") { guard(Guard.DATA) { val app = ctx.applicationContext; openAndRestore { AutoBackup.read(app, i) } } }
        act(R.string.btn_delete, "#F0544F") { askDelete(listOf(i)) }
        box.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * dp).toInt() })
    }

    private fun askDelete(l: List<AutoBackup.Item>) = AppDialog.show(ctx, s(R.string.ab_delete_q),
        message = if (l.size == 1) Bidi.ltr(date(l[0].tMs)) else f.resources.getQuantityString(R.plurals.ab_delete_msg, l.size, l.size),
        buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREEN), AppDialog.Btn(s(R.string.btn_delete), AppDialog.RED) {
            guard(Guard.DELETE) {
                val app = ctx.applicationContext
                work({ l.count { !AutoBackup.delete(app, it) } }) { r ->
                    if ((r.getOrNull() ?: l.size) > 0) Toast.makeText(app, R.string.backup_failed, Toast.LENGTH_LONG).show(); render() }
            }
        }))

    private fun choosePlace() = AppDialog.show(ctx, s(R.string.ab_place_title), message = s(R.string.ab_place_msg),
        items = listOf(s(R.string.ab_place_folder), s(R.string.ab_in_app)), checked = if (AutoBackup.folder(ctx) == null) 1 else 0,
        onItem = { i -> guard(Guard.DATA) { if (i == 0) pickFolder() else if (AutoBackup.folder(ctx) != null) setFolder(null) } })

    fun setFolder(u: Uri?) {
        val app = ctx.applicationContext
        work({ AutoBackup.setFolder(app, u) }) { r -> r.exceptionOrNull()?.let { AppDialog.info(ctx, s(R.string.backup_failed), it.message ?: it.toString()) }; render() }
    }

    private fun runNow() {
        if (busy) return
        busy = true; render()
        val app = ctx.applicationContext
        thread {
            val r = runCatching { AutoBackup.run(app) }
            busy = false
            f.activity?.runOnUiThread { if (f.isAdded && boxOf() != null) { if (r.isSuccess) Toast.makeText(app, R.string.backup_done, Toast.LENGTH_SHORT).show(); render() } }
        }
    }

    /** A new password, given twice. */
    private fun password(done: () -> Unit) {
        val a = LockPad.secretField(f.requireActivity(), R.string.lock_password); val b = LockPad.secretField(f.requireActivity(), R.string.lock_repeat_password)
        val status = label("", 14f, "#F5B83D")
        var d: android.app.Dialog? = null
        lateinit var ok: TextView
        ok = LockPad.button(f.requireActivity(), R.string.btn_save, AppDialog.GREEN) {
            when {
                a.text.length < Vault.MIN_PASSWORD -> status.text = f.getString(R.string.ab_short, Vault.MIN_PASSWORD)
                a.text.toString() != b.text.toString() -> { status.setText(R.string.lock_mismatch); b.setText("") }
                else -> {
                    ok.isEnabled = false; status.setText(R.string.ab_working)
                    val app = ctx.applicationContext; val pw = a.text.toString()
                    work({ AutoBackup.setPassword(app, pw) }) { r ->
                        d?.dismiss()
                        r.exceptionOrNull()?.let { AppDialog.info(ctx, s(R.string.backup_failed), it.message ?: it.toString()) } ?: done()
                    }
                }
            }
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            fun add(v: android.view.View, top: Int) = addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (top * dp).toInt() })
            add(a, 0); add(b, 10); add(status, 8); add(ok, 8)
        }
        d = AppDialog.show(ctx, s(R.string.ab_password), message = s(R.string.ab_password_msg), body = box, buttons = listOf(AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY)))
    }

    /** A plain ZIP at once; an encrypted one with the key kept here, else after its password. */
    fun openAndRestore(read: () -> ByteArray) {
        val app = ctx.applicationContext
        fun failed(e: Throwable) { AppDialog.info(ctx, s(R.string.backup_failed), e.message ?: e.toString()) }
        work({
            val b = read()
            if (!Vault.isVault(b)) b to null
            else AutoBackup.key(app)?.takeIf { Vault.fits(b, it) }?.let { Vault.open(b, it) to null } ?: (null to b)
        }) { r ->
            val (zip, locked) = r.getOrElse { failed(it); return@work }
            if (zip != null) { confirmRestore(zip); return@work }
            val field = LockPad.secretField(f.requireActivity(), R.string.lock_password)
            AppDialog.show(ctx, s(R.string.ab_open), message = s(R.string.ab_open_msg), body = field, buttons = listOf(
                AppDialog.Btn(s(R.string.btn_cancel), AppDialog.GREY),
                AppDialog.Btn(s(R.string.lock_unlock), AppDialog.GREEN) {
                    val pw = field.text.toString()
                    work({ Vault.open(locked!!, pw) }) { o ->
                        val e = o.exceptionOrNull()
                        if (e is Vault.WrongPassword) AppDialog.info(ctx, s(R.string.backup_failed), s(R.string.ab_wrong)) else if (e != null) failed(e) else confirmRestore(o.getOrThrow())
                    }
                }))
        }
    }
}
