// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.lock

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.vanaccess.bms.R

/**
 * GT-BMS's own fingerprint, at the bottom of the lock: it breathes while the sensor waits, shakes
 * red for a finger that is not the phone's, turns green for the right one.
 */
class FingerView(context: Context) : LinearLayout(context) {
    private val dp = resources.displayMetrics.density
    private val ring = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val icon = ImageView(context).apply {
        setImageResource(R.drawable.ic_finger)
        val p = (16 * dp).toInt(); setPadding(p, p, p, p); background = ring
        contentDescription = context.getString(R.string.lock_use_bio)
        isClickable = true; isFocusable = true
    }
    private val hint = TextView(context).apply { textSize = 13f; gravity = Gravity.CENTER; setTextColor(Color.parseColor("#9BA3B8")) }
    private var breath: ObjectAnimator? = null
    private var waits = false
    private val calm = Runnable { paint(BLUE) }

    init {
        orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(icon, LayoutParams((72 * dp).toInt(), (72 * dp).toInt()))
        addView(hint, LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        paint(BLUE)
    }

    fun onTap(f: () -> Unit) { icon.setOnClickListener { f() } }

    private fun paint(color: Int) {
        icon.imageTintList = ColorStateList.valueOf(color)
        ring.setColor(Color.argb(0x1F, Color.red(color), Color.green(color), Color.blue(color)))
        ring.setStroke((1.5f * dp).toInt(), Color.argb(0x80, Color.red(color), Color.green(color), Color.blue(color)))
    }

    /** The sensor waits for a finger ([text] says what to do). */
    fun waiting(text: Int) { hint.setText(text); paint(BLUE); waits = true; if (isAttachedToWindow) breathe() }

    fun miss(text: Int) {
        hint.setText(text); paint(RED)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        ObjectAnimator.ofFloat(icon, "translationX", 0f, -8 * dp, 8 * dp, -6 * dp, 6 * dp, 0f).setDuration(400).start()
        removeCallbacks(calm); postDelayed(calm, 900)
    }

    /** Not waiting any more. */
    fun rest(text: Int) { hint.setText(text); still(); removeCallbacks(calm); paint(GREY) }
    fun right() { still(); removeCallbacks(calm); paint(GREEN) }

    private fun breathe() {
        if (breath != null) return
        breath = ObjectAnimator.ofFloat(icon, "alpha", 1f, 0.45f).apply {
            duration = 900; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start() }
    }
    private fun still() { waits = false; breath?.cancel(); breath = null; icon.alpha = 1f }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (waits) breathe() }
    override fun onDetachedFromWindow() { still(); removeCallbacks(calm); super.onDetachedFromWindow() }

    private companion object {
        val BLUE = Color.parseColor("#4DA3FF"); val RED = Color.parseColor("#F0544F")
        val GREEN = Color.parseColor("#43D17A"); val GREY = Color.parseColor("#9BA3B8")
    }
}
