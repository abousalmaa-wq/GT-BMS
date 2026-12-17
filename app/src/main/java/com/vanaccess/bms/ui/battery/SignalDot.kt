// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.battery

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/**
 * The state of the link in the header: a red dot while disconnected; connected, a green dot with
 * up to three strokes over it, as many as the signal is strong. The figure in dBm is in Info.
 */
class SignalDot(private val dp: Float) : Drawable() {
    private var color = Color.RED
    /** Strokes lit, 0–3; null = only the dot. */
    private var bars: Int? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    /** True when something changed. */
    fun set(color: Int, bars: Int?): Boolean {
        if (color == this.color && bars == this.bars) return false
        this.color = color; this.bars = bars; invalidateSelf(); return true
    }

    override fun getIntrinsicWidth() = (20 * dp).toInt()
    override fun getIntrinsicHeight() = (16 * dp).toInt()

    override fun draw(c: Canvas) {
        val b = bounds; val x = b.exactCenterX(); val n = bars
        p.style = Paint.Style.FILL; p.color = color
        if (n == null) { c.drawCircle(x, b.exactCenterY(), 4 * dp, p); return }
        val y = b.bottom - 3 * dp
        c.drawCircle(x, y, 2.6f * dp, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.8f * dp
        for (i in 1..3) {
            p.color = if (i <= n) color else Color.parseColor("#4A5068")
            val r = (2.2f + i * 3.1f) * dp
            c.drawArc(x - r, y - r, x + r, y + r, 228f, 84f, false, p)
        }
    }

    override fun setAlpha(a: Int) { p.alpha = a }
    override fun setColorFilter(f: ColorFilter?) { p.colorFilter = f }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** Strokes for a signal in dBm (the limits of Fmt.signal). */
        fun bars(dbm: Int) = when { dbm >= -65 -> 3; dbm >= -80 -> 2; dbm >= -90 -> 1; else -> 0 }
    }
}
