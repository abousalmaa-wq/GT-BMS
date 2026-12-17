// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.lock

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.vanaccess.bms.R

/** Covers the app until it is unlocked; also removes a forgotten lock after the phone's own one. */
class LockActivity : AppCompatActivity() {

    companion object {
        private const val RECOVER = "recover"
        fun unlock(a: Activity) { a.startActivity(Intent(a, LockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
        fun recover(a: Activity) { a.startActivity(Intent(a, LockActivity::class.java).putExtra(RECOVER, true)) }
    }

    private val recovering get() = intent.getBooleanExtra(RECOVER, false)

    private val phoneLock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && AppLock.recovery(this)) {
            AppLock.off(this)
            Toast.makeText(this, R.string.lock_removed, Toast.LENGTH_LONG).show()
            close()
        } else if (recovering) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacy(this)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (recovering) finish() else moveTaskToBack(true) }
        })
        if (recovering) { if (savedInstanceState == null) askPhone(); return }
        val dp = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding((32 * dp).toInt(), (32 * dp).toInt(), (32 * dp).toInt(), (32 * dp).toInt())
        }
        // Equal spaces above and below keep the pattern in the middle, the fingerprint at the foot of the screen
        fun space() = box.addView(android.view.View(this), LinearLayout.LayoutParams(1, 0, 1f))
        space()
        box.addView(android.widget.ImageView(this).apply { setImageResource(R.mipmap.ic_launcher) }, LinearLayout.LayoutParams((76 * dp).toInt(), (76 * dp).toInt()))
        box.addView(LockPad.label(this, getString(R.string.app_name), 22f, "#FFFFFF", bold = true).apply { setPadding(0, (8 * dp).toInt(), 0, (14 * dp).toInt()) })
        val foot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (20 * dp).toInt(), 0, 0) }
        box.addView(LockPad(this, { close() }, { askPhone() }, foot), LinearLayout.LayoutParams(minOf((340 * dp).toInt(), resources.displayMetrics.widthPixels - (64 * dp).toInt()), -2))
        space()
        box.addView(foot, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply { isFillViewport = true; setBackgroundColor(Color.parseColor("#12141C")); addView(box) })
    }

    override fun onResume() {
        super.onResume()
        if (recovering) return
        if (!AppLock.mustUnlock(this)) close()
    }

    private fun close() {
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    private fun askPhone() {
        val i = getSystemService(android.app.KeyguardManager::class.java)
            ?.createConfirmDeviceCredentialIntent(getString(R.string.lock_forgot), getString(R.string.lock_forgot_phone))
        if (i != null) phoneLock.launch(i) else if (recovering) finish()
    }
}

/** Nothing of the app in the list of recent apps. Screenshots stay possible where Android tells the two apart. */
fun applyPrivacy(a: Activity) {
    val hide = AppLock.hideRecents(a)
    if (android.os.Build.VERSION.SDK_INT >= 33) a.setRecentsScreenshotEnabled(!hide)
    else if (hide) a.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    else a.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
}
