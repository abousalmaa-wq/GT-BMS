// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.lock

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.vanaccess.bms.R
import com.vanaccess.bms.ui.AppDialog
import kotlin.concurrent.thread

/** Asks for the password or pattern (and fingerprint): whole screen in [LockActivity], a dialog for one operation. */
class LockPad(private val act: Activity, private val onOk: () -> Unit, private val onForgot: () -> Unit,
              /** Where the fingerprint goes; null = under the rest. */ fingerAt: ViewGroup? = null) : LinearLayout(act) {
    private val dp = resources.displayMetrics.density
    private val pattern = if (AppLock.kind(act) == AppLock.PATTERN) PatternView(act) else null
    private val field = if (pattern == null) secretField(act, R.string.lock_password) else null
    private val status = label(act, "", 14f, "#F5B83D")
    private val okBtn = button(act, R.string.lock_unlock, AppDialog.GREEN) { submit(field?.text.toString()) }
    private val finger = if (AppLock.bio(act)) FingerView(act) else null
    private var listening = false
    /** This phone reads the finger only in its own window, opened by a tap and never unasked. */
    private var onlyPrompt = false
    private var busy = false
    private val tick = object : Runnable { override fun run() { showWait() } }

    init {
        orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(label(act, act.getString(if (pattern != null) R.string.lock_draw else R.string.lock_enter), 15f, "#C9CFDD"))
        if (pattern != null) {
            pattern.onDone = { if (it.length < LockRules.MIN) { pattern.reset(true); status.setText(R.string.lock_short_pattern) } else submit(it) }
            addView(pattern, LayoutParams(-2, -2).apply { topMargin = (10 * dp).toInt() })
        } else {
            field!!.imeOptions = EditorInfo.IME_ACTION_DONE
            field.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { submit(field.text.toString()); true } else false }
            addView(field, wide(12))
        }
        addView(status, wide(8))
        if (pattern == null) addView(okBtn, wide(8))
        if (AppLock.recovery(act)) addView(label(act, act.getString(R.string.lock_forgot), 14f, "#4DA3FF").apply {
            setPadding(0, (14 * dp).toInt(), 0, (6 * dp).toInt()); setOnClickListener { onForgot() } }, wide(4))
        finger?.let { f ->
            f.onTap { if (onlyPrompt) prompt() else listen() }
            if (fingerAt != null) fingerAt.addView(f, LayoutParams(-1, -2)) else addView(f, wide(12))
        }
    }

    private fun wide(top: Int) = LayoutParams(-1, -2).apply { topMargin = (top * dp).toInt() }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); showWait() }
    override fun onDetachedFromWindow() { removeCallbacks(tick); Bio.stop(); super.onDetachedFromWindow() }

    // The sensor is listened to while the lock is in front, and again each time it comes back
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has && !onlyPrompt) listen() }

    private fun listen() {
        val f = finger ?: return
        if (listening || !AppLock.bio(act) || act.isFinishing) return
        listening = true
        f.waiting(R.string.lock_bio_touch)
        Bio.listen(act, false, { f.miss(R.string.lock_bio_miss) }) { r -> listening = false; answer(r) }
    }

    /** Android's own window. */
    private fun prompt() {
        if (listening) return
        listening = true
        Bio.ask(act, false, act.getString(R.string.app_name), act.getString(R.string.lock_bio_touch),
            act.getString(if (pattern != null) R.string.lock_use_pattern else R.string.lock_use_password)) { r -> listening = false; answer(r) }
    }

    private fun answer(r: String) {
        val f = finger ?: return
        when (r) {
            "ok" -> { f.right(); AppLock.bioPassed(act); onOk() }
            // The phone's fingerprints changed: only the password may bring the fingerprint back
            "changed" -> { AppLock.setBio(act, false); f.visibility = View.GONE; status.setText(R.string.lock_bio_changed) }
            "lockout" -> f.rest(R.string.lock_bio_lockout)
            "prompt", "no" -> { onlyPrompt = true; f.waiting(R.string.lock_bio_tap) }
            else -> f.rest(R.string.lock_bio_tap)
        }
    }

    private fun submit(secret: String) {
        if (busy || secret.isEmpty() || AppLock.waitLeftMs(act) > 0) return
        busy = true; enable(false)
        val app = act.applicationContext
        thread {
            val ok = AppLock.check(app, secret)
            if (ok) AppLock.passed()
            act.runOnUiThread {
                busy = false
                if (ok) { onOk(); return@runOnUiThread }
                field?.setText(""); pattern?.reset(true)
                status.setText(R.string.lock_wrong)
                enable(true)
                if (AppLock.waitLeftMs(app) > 0) showWait()
            }
        }
    }

    private fun enable(v: Boolean) { field?.isEnabled = v; pattern?.isEnabled = v; okBtn.isEnabled = v; okBtn.alpha = if (v) 1f else 0.5f }

    private fun showWait() {
        removeCallbacks(tick)
        val left = AppLock.waitLeftMs(act)
        if (left <= 0) { if (!busy) { if (!(field?.isEnabled ?: pattern!!.isEnabled)) status.text = ""; enable(true) }; return }
        enable(false)
        val s = (left + 999) / 1000
        status.text = act.getString(R.string.lock_wait, com.vanaccess.bms.text.Bidi.ltr(String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60)))
        postDelayed(tick, 500)
    }

    companion object {
        fun label(a: Activity, t: String, size: Float, color: String, bold: Boolean = false) = TextView(a).apply {
            text = t; textSize = size; setTextColor(Color.parseColor(color)); gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

        fun button(a: Activity, t: Int, color: Int, click: () -> Unit) = TextView(a).apply {
            val dp = resources.displayMetrics.density
            setText(t); textSize = 15f; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 14 * dp; setColor(color) }
            setOnClickListener { click() }
        }

        fun secretField(a: Activity, hint: Int): EditText = AppDialog.input(a, "", a.getString(hint),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply { isSaveEnabled = false }

        /** One operation: the fingerprint is waited for at the foot of the same dialog. */
        fun dialog(act: Activity, action: () -> Unit) {
            if (act.isFinishing) return
            var d: android.app.Dialog? = null
            val pad = LockPad(act, { d?.dismiss(); action() }, { d?.dismiss(); LockActivity.recover(act) })
            d = AppDialog.show(act, "🔒 " + act.getString(R.string.lock_needed), body = pad,
                buttons = listOf(AppDialog.Btn(act.getString(R.string.btn_cancel), AppDialog.GREY)))
        }

        /** Turning the fingerprint on: one finger, read under GT-BMS's own design. */
        fun enrol(act: Activity, done: (Boolean) -> Unit) {
            val f = FingerView(act)
            var d: android.app.Dialog? = null
            var over = false
            fun end(ok: Boolean) { if (over) return; over = true; runCatching { d?.dismiss() }; done(ok) }
            fun ask() = Bio.ask(act, true, act.getString(R.string.lock_bio), act.getString(R.string.lock_bio_touch), act.getString(R.string.btn_cancel)) { end(it == "ok") }
            d = AppDialog.show(act, act.getString(R.string.lock_bio), body = f, buttons = listOf(AppDialog.Btn(act.getString(R.string.btn_cancel), AppDialog.GREY)))
            d.setOnDismissListener { if (!over) { Bio.stop(); Bio.forget(); end(false) } }
            f.waiting(R.string.lock_bio_touch)
            Bio.listen(act, true, { f.miss(R.string.lock_bio_miss) }) { r ->
                if (over) return@listen
                when (r) {
                    "ok" -> { f.right(); f.postDelayed({ end(true) }, 350) }
                    "prompt" -> { f.waiting(R.string.lock_bio_tap); f.onTap { ask() }; ask() }
                    "lockout" -> f.rest(R.string.lock_bio_lockout)
                    else -> end(false)
                }
            }
        }

        /** A new password or pattern, given twice. */
        fun create(act: Activity, kind: String, done: () -> Unit) {
            var d: android.app.Dialog? = null
            val dp = act.resources.displayMetrics.density
            val box = LinearLayout(act).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            fun wide(top: Int) = LayoutParams(-1, -2).apply { topMargin = (top * dp).toInt() }
            val status = label(act, "", 14f, "#F5B83D")
            fun save(secret: String) {
                val app = act.applicationContext
                thread { AppLock.set(app, kind, secret); act.runOnUiThread { d?.dismiss(); done() } }
            }
            if (kind == AppLock.PATTERN) {
                val head = label(act, act.getString(R.string.lock_new_pattern), 15f, "#C9CFDD")
                val v = PatternView(act)
                var first: String? = null
                v.onDone = { p ->
                    when {
                        p.length < LockRules.MIN -> { v.reset(true); status.setText(R.string.lock_short_pattern) }
                        first == null -> { first = p; v.reset(); status.text = ""; head.setText(R.string.lock_repeat_pattern) }
                        first != p -> { first = null; v.reset(true); status.setText(R.string.lock_mismatch); head.setText(R.string.lock_new_pattern) }
                        else -> { v.isEnabled = false; save(p) }
                    }
                }
                box.addView(head, wide(0)); box.addView(v, LayoutParams(-2, -2).apply { topMargin = (10 * dp).toInt() }); box.addView(status, wide(8))
            } else {
                val a = secretField(act, R.string.lock_password); val b = secretField(act, R.string.lock_repeat_password)
                lateinit var ok: TextView
                ok = button(act, R.string.btn_save, AppDialog.GREEN) {
                    when {
                        a.text.length < LockRules.MIN -> status.setText(R.string.lock_short_password)
                        a.text.toString() != b.text.toString() -> { status.setText(R.string.lock_mismatch); b.setText("") }
                        else -> { ok.isEnabled = false; save(a.text.toString()) }
                    }
                }
                box.addView(a, wide(0)); box.addView(b, wide(10)); box.addView(status, wide(8)); box.addView(ok, wide(8))
            }
            d = AppDialog.show(act, act.getString(if (kind == AppLock.PATTERN) R.string.lock_pattern else R.string.lock_password), body = box,
                buttons = listOf(AppDialog.Btn(act.getString(R.string.btn_cancel), AppDialog.GREY)))
        }
    }
}
