// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.ui.battery

import com.vanaccess.bms.reports.CellVerdict.Level as CellLevel
import com.vanaccess.bms.reports.CellVerdict.Why as CellWhy
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.formatter.ValueFormatter
import com.google.android.material.card.MaterialCardView
import com.google.android.material.tabs.TabLayout
import com.vanaccess.bms.R
import com.vanaccess.bms.ble.BleService
import com.vanaccess.bms.ble.BmsBasicInfo
import com.vanaccess.bms.ble.drivers.BmsDrivers
import com.vanaccess.bms.ble.drivers.DetailKey
import com.vanaccess.bms.ble.drivers.Feature
import com.vanaccess.bms.ble.drivers.HistoryRecord
import com.vanaccess.bms.ble.drivers.ParamItem
import com.vanaccess.bms.data.AppPreferences
import com.vanaccess.bms.databinding.FragmentBatteryBinding
import com.vanaccess.bms.ui.L10n
import com.vanaccess.bms.ui.MainActivity
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Battery screen for every driver-based BMS: Live / Cells / Info / History tabs.
 * Tabs appear according to what the active protocol supports.
 */
class BatteryScreen(
    private val fragment: Fragment,
    private val b: FragmentBatteryBinding,
    private val prefs: AppPreferences
) {
    /** Fixed: background work and timers may outlive the fragment, which then has no context. */
    private val ctx: Context = fragment.requireContext()
    private val dp = ctx.resources.displayMetrics.density

    private val cGreen = Color.parseColor("#43D17A")
    private val cBlue = Color.parseColor("#4DA3FF")
    private val cOrange = Color.parseColor("#F5B83D")
    private val cRed = Color.parseColor("#F0544F")
    private val cGrey = Color.parseColor("#9BA3B8")
    private val cTile = Color.parseColor("#262A3B")

    private enum class Page { LIVE, CELLS, REPORTS, INFO, HISTORY, NOTIFS }
    private var pages = listOf<Page>()
    private var lastInfo: BmsBasicInfo? = null
    private var lastCells: List<Double> = emptyList()
    private val historyAdapter = HistoryAdapter()
    private val reports = ReportsView(fragment, b)
    private var learned: Pair<Double, Double>? = null
    /** False until this battery's trips were read: a vehicle default shown meanwhile would be a wrong range. */
    private var learnedReady = false
    private var lastRange: com.vanaccess.bms.reports.RangeEstimator.Result? = null
    private var lastEstRemainAh: Double? = null

    fun setup() {
        b.tvDeviceName.text = prefs.selectedDeviceName ?: ctx.getString(R.string.lbl_battery)
        setupBatterySwitcher()
        // Side swipe between Cells / Reports / Info / History (not on Live, which has no tabs)
        b.pageContainer.onSwipe = { next ->
            val to = b.tabs.selectedTabPosition + if (next) 1 else -1
            if (liveMode || to !in 0 until b.tabs.tabCount) false
            else { b.tabs.getTabAt(to)?.select(); true }
        }
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val p = tab.tag as Page
                if (liveMode) return
                prefs.lastBatteryTab = p.name
                MainActivity.batteryTabIcon.value = iconFor(p)
                showPage(p)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        rebuildTabs(BleService.activeFeatures.value ?: emptySet())
        setupChart()
        reports.setup()
        b.rvHistory.layoutManager = LinearLayoutManager(ctx)
        b.rvHistory.adapter = historyAdapter
        b.btnHistory.setOnClickListener {
            val svc = (fragment.activity as? MainActivity)?.getBleService()
            // While loading, the same button stops the download
            if (BleService.historyLoading.value == true) svc?.cancelHistory() else svc?.requestHistory()
        }
        applyDesign()
        observe()

        // Back on any other tab returns to Live before leaving the screen
        fragment.requireActivity().onBackPressedDispatcher.addCallback(fragment.viewLifecycleOwner,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!liveMode) {
                        MainActivity.batteryMode.value = MainActivity.MODE_LIVE
                    } else {
                        isEnabled = false
                        fragment.requireActivity().onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            })
    }

    // ── Tabs ─────────────────────────────────────────────────────────────────

    private fun rebuildTabs(features: Set<Feature>) {
        // Live is its own screen (central button); the Battery tabs start at Cells
        val wanted = buildList {
            add(Page.CELLS); add(Page.REPORTS); add(Page.INFO)
            if (Feature.HISTORY in features) add(Page.HISTORY)
            add(Page.NOTIFS)
        }
        if (wanted == pages) return
        val current = b.tabs.getTabAt(b.tabs.selectedTabPosition)?.tag as? Page ?: savedTab()
        pages = wanted
        b.tabs.removeAllTabs()
        wanted.forEach { p ->
            val title = when (p) {
                Page.LIVE -> R.string.tab_live; Page.CELLS -> R.string.tab_cells
                Page.REPORTS -> R.string.tab_reports
                Page.INFO -> R.string.tab_info; Page.HISTORY -> R.string.tab_history
                Page.NOTIFS -> R.string.tab_notifs
            }
            b.tabs.addTab(b.tabs.newTab().setText(title).setTag(p), p == current)
        }
        if (current !in wanted) b.tabs.getTabAt(0)?.select()
        if (!liveMode) showPage(b.tabs.getTabAt(b.tabs.selectedTabPosition)?.tag as? Page ?: Page.CELLS)
    }

    // ── Saved batteries: switch from the header ──────────────────────────────

    /** The address the header and reports were last drawn for: an automatic switch changes it. */
    private var shownAddress: String? = null

    /**
     * With two or more saved batteries, tapping the name lists them, the ones heard nearby
     * marked with their signal; picking one connects to it. Called again on every connection
     * change, so a switch made by the app itself shows at once.
     */
    private fun setupBatterySwitcher() {
        val saved = prefs.savedBatteries
        val name = prefs.selectedDeviceName ?: ctx.getString(R.string.lbl_battery)
        if (shownAddress != null && shownAddress != prefs.selectedDeviceAddress) { reports.reload(); refreshLearned() }
        shownAddress = prefs.selectedDeviceAddress
        if (saved.size < 2) { b.tvDeviceName.text = name; b.tvDeviceName.setOnClickListener(null); return }
        b.tvDeviceName.text = "$name  ⇅"
        // Hear who is around now, so the list can mark them by the time it is opened
        (fragment.activity as? MainActivity)?.getBleService()?.listenBriefly()
        b.tvDeviceName.setOnClickListener {
            val svc = (fragment.activity as? MainActivity)?.getBleService()
            val now = android.os.SystemClock.uptimeMillis()
            val list = prefs.savedBatteries
            val current = list.indexOfFirst { it.address == prefs.selectedDeviceAddress }
            com.vanaccess.bms.ui.AppDialog.show(ctx, ctx.getString(R.string.switch_battery),
                items = list.map { sb ->
                    val heard = svc?.nearby?.get(sb.address)?.takeIf { now - it.first < 60_000L }
                    com.vanaccess.bms.text.Bidi.joinAll(listOf(sb.name,
                        com.vanaccess.bms.ble.drivers.BmsDrivers.byId(sb.protocol)?.displayName ?: sb.protocol.ifBlank { null },
                        heard?.let { com.vanaccess.bms.ui.Fmt.str(ctx, R.string.battery_nearby, it.second) }))
                },
                checked = current,
                onItem = { i ->
                    val sb = list[i]
                    if (sb.address == prefs.selectedDeviceAddress) return@show
                    if (svc != null) svc.switchTo(sb) else {
                        prefs.selectedDeviceAddress = sb.address; prefs.selectedDeviceName = sb.name
                    }
                    b.tvDeviceName.text = sb.name + "  ⇅"
                    reports.reload()      // (the connection change that follows draws the rest)
                },
                buttons = listOf(com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.btn_cancel), com.vanaccess.bms.ui.AppDialog.GREY)))
        }
    }

    // ── Live screen vs. Battery sub-tabs ─────────────────────────────────────

    private var liveMode = true

    private fun savedTab(): Page = runCatching { Page.valueOf(prefs.lastBatteryTab) }.getOrDefault(Page.CELLS)
        .takeIf { it != Page.LIVE } ?: Page.CELLS

    /** The central button: Live on its own, without the sub-tab row. */
    private fun enterLive() {
        liveMode = true
        b.pageContainer.enabledSwipe = false
        b.tabs.visibility = View.GONE
        showPage(Page.LIVE)
        b.pageLive.scrollTo(0, 0)
    }

    /** The Battery button: back to the last sub-tab used (Cells the first time). */
    private fun enterTabs() {
        liveMode = false
        b.pageContainer.enabledSwipe = true
        b.tabs.visibility = View.VISIBLE
        val want = savedTab()
        val tab = (0 until b.tabs.tabCount).map { b.tabs.getTabAt(it) }.firstOrNull { it?.tag == want } ?: b.tabs.getTabAt(0)
        if (tab != null && !tab.isSelected) tab.select() else showPage(tab?.tag as? Page ?: Page.CELLS)
        MainActivity.batteryTabIcon.value = iconFor(tab?.tag as? Page ?: Page.CELLS)
    }

    private fun iconFor(p: Page) = when (p) {
        Page.CELLS -> R.drawable.ic_tab_cells
        Page.REPORTS -> R.drawable.ic_tab_reports
        Page.INFO -> R.drawable.ic_tab_info
        Page.HISTORY -> R.drawable.ic_tab_history
        Page.NOTIFS -> R.drawable.ic_tab_notifs
        Page.LIVE -> R.drawable.ic_battery
    }

    /** Riding design: keep the screen on while the Live tab is visible. */
    private fun updateKeepScreenOn(p: Page) {
        val w = fragment.activity?.window ?: return
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (design == "ride" && p == Page.LIVE) w.addFlags(flag) else w.clearFlags(flag)
    }

    private fun showPage(p: Page) {
        updateKeepScreenOn(p); livePage = p == Page.LIVE; watchSatellites()
        b.pageLive.visibility = if (p == Page.LIVE) View.VISIBLE else View.GONE
        b.pageCells.visibility = if (p == Page.CELLS) View.VISIBLE else View.GONE
        b.pageInfo.visibility = if (p == Page.INFO) View.VISIBLE else View.GONE
        b.pageHistory.visibility = if (p == Page.HISTORY) View.VISIBLE else View.GONE
        b.pageReports.visibility = if (p == Page.REPORTS) View.VISIBLE else View.GONE
        b.pageNotifs.visibility = if (p == Page.NOTIFS) View.VISIBLE else View.GONE
        if (p == Page.REPORTS) reports.reload()
        if (p == Page.NOTIFS) renderNotifs()
    }

    // ── Notifications: everything the app posted, newest first ────────────────

    /** Entries chosen for deletion; null = not choosing. */
    private var notifPick: MutableSet<String>? = null

    private fun renderNotifs() {
        val items = com.vanaccess.bms.data.NotifLog.all(ctx)
        val AD = com.vanaccess.bms.ui.AppDialog
        val box = b.boxNotifs
        box.removeAllViews()
        val pick = notifPick?.also { p -> p.retainAll(items.map { it.key }.toSet()) }
        if (items.isEmpty()) notifPick = null
        b.tvNotifsCount.text = if (pick != null) com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_selected, pick.size, items.size)
            else com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_count, items.size)
        b.btnNotifsAll.visibility = if (pick != null) View.VISIBLE else View.GONE
        b.btnNotifsAll.setOnClickListener {
            notifPick?.let { p -> if (p.size == items.size) p.clear() else p.addAll(items.map { it.key }) }; renderNotifs()
        }
        b.btnNotifsSelect.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        b.btnNotifsSelect.text = ctx.getString(if (pick != null) R.string.btn_cancel else R.string.notifs_select)
        b.btnNotifsSelect.setOnClickListener { notifPick = if (notifPick == null) mutableSetOf() else null; renderNotifs() }
        b.btnNotifsClear.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        if (pick != null) {
            b.btnNotifsClear.text = com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_delete_n, pick.size)
            b.btnNotifsClear.isEnabled = pick.isNotEmpty()
            b.btnNotifsClear.setOnClickListener {
                val chosen = pick.toSet()
                AD.show(ctx, ctx.getString(R.string.notifs_delete_q),
                    message = com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_delete_msg, chosen.size), buttons = listOf(
                        com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.btn_cancel), AD.GREEN),
                        com.vanaccess.bms.ui.AppDialog.Btn(com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_delete_n, chosen.size), AD.RED) {
                            com.vanaccess.bms.lock.AppLock.guard(fragment.activity, com.vanaccess.bms.lock.AppLock.Guard.DELETE) {
                                notifPick = null
                                com.vanaccess.bms.data.NotifLog.remove(ctx, chosen) } }))
            }
        } else {
            b.btnNotifsClear.text = ctx.getString(R.string.notif_log_clear)
            b.btnNotifsClear.isEnabled = true
            b.btnNotifsClear.setOnClickListener {
                AD.show(ctx, ctx.getString(R.string.notif_log_clear_q),
                    message = com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notif_log_clear_msg, items.size), buttons = listOf(
                        com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.btn_cancel), AD.GREEN),
                        com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.notif_log_clear), AD.RED) {
                            com.vanaccess.bms.lock.AppLock.guard(fragment.activity, com.vanaccess.bms.lock.AppLock.Guard.DELETE) { com.vanaccess.bms.data.NotifLog.clear(ctx) } }))
            }
        }
        // Automatic clearing, also reachable from here (the same setting as in Settings › Alarms)
        fun autoLabel(days: Int) = if (days <= 0) ctx.getString(R.string.notifs_auto_off)
            else ctx.resources.getQuantityString(R.plurals.notifs_auto_days, days, days)
        b.tvNotifsAuto.text = com.vanaccess.bms.ui.Fmt.str(ctx, R.string.notifs_auto, autoLabel(prefs.notifAutoClearDays)) + "  ▾"
        b.tvNotifsAuto.setOnClickListener {
            val all = com.vanaccess.bms.data.NotifLog.AUTO_DAYS
            AD.show(ctx, ctx.getString(R.string.notifs_auto_title), items = all.map { autoLabel(it) },
                checked = all.indexOf(prefs.notifAutoClearDays), onItem = { i -> prefs.notifAutoClearDays = all[i]; renderNotifs() })
        }
        if (items.isEmpty()) { box.addView(label(ctx.getString(R.string.notif_log_empty), cGrey, 13f).apply { setPadding(0, (12 * dp).toInt(), 0, 0) }); return }
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.US)
        items.forEach { e ->
            val chosen = pick?.contains(e.key) == true
            box.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14 * dp; setColor(cTile)
                    if (chosen) setStroke((2 * dp).toInt(), cBlue)
                }
                val head = (if (pick != null) (if (chosen) "☑  " else "☐  ") else "") + "\u2066" + fmt.format(java.util.Date(e.tMs)) + "\u2069"
                addView(label(head, if (chosen) cBlue else cGrey, 12f))
                addView(label(e.title, Color.WHITE, 14f, bold = true).apply { setPadding(0, (2 * dp).toInt(), 0, (2 * dp).toInt()) })
                addView(label(e.text, Color.parseColor("#C9CFDD"), 13f))
                fun toggle() { notifPick?.let { p -> if (!p.remove(e.key)) p.add(e.key) }; renderNotifs() }
                // Long press starts choosing with this one; while choosing, a tap adds or removes
                setOnLongClickListener { if (notifPick == null) notifPick = mutableSetOf(); toggle(); true }
                setOnClickListener { if (notifPick != null) toggle() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = (8 * dp).toInt() })
        }
    }

    // ── Observers ────────────────────────────────────────────────────────────

    private fun observe() {
        val owner = fragment.viewLifecycleOwner
        BleService.connectionState.observe(owner) { updateHeader(); setupBatterySwitcher(); watchSatellites() }
        BleService.connectionState.observe(owner) { updateHeader(); setupBatterySwitcher(); lastInfo?.let { renderLive(it) } }
        BleService.signalDbm.observe(owner) { updateHeader(); showSignal() }
        BleService.cellStats.observe(owner) { renderCellTrend(it) }
        // Central Live button in the bottom bar
        // Central button (Live) vs. Battery button (last sub-tab)
        MainActivity.batteryMode.observe(owner) { m ->
            if (m == MainActivity.MODE_TABS) enterTabs() else enterLive()
        }
        handler.post(ticker)
        owner.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onResume(o: androidx.lifecycle.LifecycleOwner) { inFront = true; updateGpsWarning(); watchSatellites() }
            override fun onPause(o: androidx.lifecycle.LifecycleOwner) { inFront = false; watchSatellites() }
            override fun onDestroy(o: androidx.lifecycle.LifecycleOwner) {
                handler.removeCallbacks(ticker); satellites.stop()
                fragment.activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        })
        BleService.activeDriverName.observe(owner) { updateHeader(); renderInfo() }
        BleService.activeFeatures.observe(owner) { rebuildTabs(it) }
        BleService.basicInfo.observe(owner) { info ->
            lastInfo = info
            b.tvWaiting.visibility = if (info == null) View.VISIBLE else View.GONE
            b.liveContent.visibility = if (info == null) View.GONE else View.VISIBLE
            if (info != null) renderLive(info)
        }
        BleService.cellVoltages.observe(owner) { cells ->
            if (cells != null && cells.isNotEmpty()) { lastCells = cells; renderCells(cells); renderLive(lastInfo ?: return@observe) }
        }
        BleService.deviceDetails.observe(owner) { d ->
            val clock = d[DetailKey.CLOCK]
            b.tvBmsClock.visibility = if (clock != null) View.VISIBLE else View.GONE
            b.tvBmsClock.text = clock?.replace(' ', '\n')
            d[DetailKey.MODEL]?.let { if (prefs.selectedDeviceName.isNullOrBlank()) b.tvDeviceName.text = it }
            renderInfo()
        }
        BleService.bmsParams.observe(owner) { renderInfo() }
        BleService.bmsHistory.observe(owner) { renderHistory() }
        BleService.historyLoading.observe(owner) { renderHistory() }
        BleService.historyCacheSaved.observe(owner) { loadHistoryCache() }
        com.vanaccess.bms.reports.SessionRecorder.liveSpeedKmh.observe(owner) { lastInfo?.let { renderVehicleTiles(it) } }
        com.vanaccess.bms.reports.SessionRecorder.activeTrip.observe(owner) { renderBanner() }
        com.vanaccess.bms.reports.SessionRecorder.activeCharge.observe(owner) { renderBanner() }
        com.vanaccess.bms.reports.SessionRecorder.activeDischarge.observe(owner) { renderBanner() }
        com.vanaccess.bms.reports.SessionRecorder.standbyLive.observe(owner) { renderBanner() }
        com.vanaccess.bms.reports.SessionRecorder.savedCount.observe(owner) { refreshLearned(); refreshAdviceContext(); refreshTripCell() }
        BleService.bmsParams.observe(owner) { refreshAdviceContext() }
        com.vanaccess.bms.data.NotifLog.changed.observe(owner) { if (b.pageNotifs.visibility == View.VISIBLE) renderNotifs() }
    }

    /** A vehicle whose trips would have no distance: say so before the ride, tap to fix. */
    private fun updateGpsWarning() {
        val p = com.vanaccess.bms.ui.GpsNotice.problem(ctx)
        b.tvGpsWarning.visibility = if (p == null) View.GONE else View.VISIBLE
        if (p == null) return
        b.tvGpsWarning.text = "📍 " + ctx.getString(if (p == com.vanaccess.bms.ui.GpsNotice.Problem.OFF) R.string.gps_off_banner else R.string.gps_perm_banner)
        b.tvGpsWarning.background = GradientDrawable().apply {
            cornerRadius = 14 * dp; setColor(Color.argb(0x26, 0xF5, 0xB8, 0x3D)); setStroke((1 * dp).toInt(), cOrange)
        }
        b.tvGpsWarning.setOnClickListener {
            if (p == com.vanaccess.bms.ui.GpsNotice.Problem.PERMISSION) (fragment.activity as? MainActivity)?.ensureLocationPermission()
            else runCatching { ctx.startActivity(com.vanaccess.bms.ui.GpsNotice.fixIntent(ctx, p)) }
        }
    }

    private val signalDot = SignalDot(dp)

    private fun updateHeader() {
        val state = BleService.connectionState.value ?: BleService.ConnectionState.DISCONNECTED
        val (txt, col) = when (state) {
            BleService.ConnectionState.CONNECTED -> R.string.st_connected to cGreen
            BleService.ConnectionState.CONNECTING -> R.string.st_connecting to cOrange
            BleService.ConnectionState.RECONNECTING -> R.string.st_reconnecting to cOrange
            BleService.ConnectionState.SCANNING -> R.string.st_scanning to cBlue
            BleService.ConnectionState.DISCONNECTED -> R.string.st_disconnected to cRed
        }
        val connected = state == BleService.ConnectionState.CONNECTED
        val driver = BleService.activeDriverName.value?.takeIf { connected }
        // While the battery is out of reach, say how old the shown data is
        val age = BleService.lastDataMs.takeIf { !connected && it > 0 }?.let { lastUpdateText(it) }
        b.tvConnLine.textDirection = com.vanaccess.bms.ui.Fmt.dir(ctx)
        // The strength as strokes over the dot; the figure is in Info
        val dbm = BleService.signalDbm.value?.takeIf { connected }
        if (b.tvConnLine.compoundDrawablesRelative[0] !== signalDot) {
            b.tvConnLine.compoundDrawablePadding = (6 * dp).toInt()
            b.tvConnLine.setCompoundDrawablesRelativeWithIntrinsicBounds(signalDot, null, null, null)
        }
        signalDot.set(col, dbm?.let { SignalDot.bars(it) })
        b.tvConnLine.text = com.vanaccess.bms.text.Bidi.join(ctx.getString(txt), driver, age)
        b.tvConnLine.contentDescription = com.vanaccess.bms.text.Bidi.join(ctx.getString(txt), driver,
            dbm?.let { ctx.getString(R.string.info_signal) + " " + ctx.getString(com.vanaccess.bms.ui.Fmt.signal(it).first) }, age)
        b.tvConnLine.setTextColor(col)
        // Keep the UI bright even while offline / reconnecting
        b.liveContent.alpha = 1f
        b.tvBmsClock.alpha = 1f
    }

    /** "Last update: 6 min ago" (minutes / hours / days). */
    private fun lastUpdateText(ms: Long): String {
        val min = ((System.currentTimeMillis() - ms) / 60_000L).coerceAtLeast(0)
        val ago = when {
            min < 1 -> ctx.getString(R.string.ago_now)
            min < 60 -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.ago_min, min.toInt())
            min < 48 * 60 -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.ago_hours, (min / 60).toInt())
            else -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.ago_days, (min / 1440).toInt())
        }
        return com.vanaccess.bms.ui.Fmt.str(ctx, R.string.last_update, ago)
    }

    // A handler of its own: the view is already detached when the fragment's view is destroyed, and
    // View.removeCallbacks then no longer reaches the main queue (this stopped the app 30 s after leaving it)
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { updateHeader(); updateGpsWarning(); watchSatellites(); handler.postDelayed(this, 30_000L) }
        
            
    }

    // ── Live ─────────────────────────────────────────────────────────────────

    private fun fmt(pattern: String, vararg a: Any) = String.format(Locale.US, pattern, *a)

    private fun temp(c: Double): String =
        if (prefs.temperatureUnit == "F") fmt("%.0f°F", c * 9 / 5 + 32) else fmt("%.0f°C", c)

    private fun formatSoc(v: Double): String =
        if (v >= 99.95) "100%" else fmt("%.1f%%", v.coerceAtLeast(0.0))

    private fun renderLive(info: BmsBasicInfo) {
        val regen = com.vanaccess.bms.reports.SessionRecorder.regen(info.current)
        val charging = info.current > 0.1 && !regen
        val discharging = info.current < -0.1

        val connected = BleService.connectionState.value == BleService.ConnectionState.CONNECTED
        val baseSoc = info.socPrecise ?: info.soc.toDouble()
        val elapsedMs = if (!connected && BleService.lastDataMs > 0L)
            (System.currentTimeMillis() - BleService.lastDataMs).coerceAtLeast(0L) else 0L
        val offlineEst = elapsedMs >= 60_000L
        val estCharging = offlineEst && info.current > 0.5 && !regen
        val capAh = if (info.fullCapacity > 0.0) info.fullCapacity else 30.0
        val displaySoc = if (offlineEst) {
            val hoursElapsed = elapsedMs / 3_600_000.0
            if (estCharging) {
                (baseSoc + (info.current * hoursElapsed / capAh) * 100.0).coerceIn(0.0, 100.0)
            } else {
                (baseSoc - (2.5 * hoursElapsed / 24.0)).coerceIn(0.0, 100.0)
            }
        } else {
            baseSoc
        }
        val displaySocInt = Math.round(displaySoc).toInt().coerceIn(0, 100)
        // Start from the BMS's last actual remaining Ah so disconnecting never causes a 0.2 Ah jump
        val deltaAh = (displaySoc - baseSoc) / 100.0 * capAh
        val displayRemainAh = if (offlineEst) {
            val baseAh = if (info.remainCapacity > 0.0) info.remainCapacity else capAh * baseSoc / 100.0
            (baseAh + deltaAh).coerceIn(0.0, capAh)
        } else {
            info.remainCapacity
        }
        lastEstRemainAh = if (offlineEst) displayRemainAh else null

        b.gauge.level = displaySocInt
        b.gauge.charging = charging
        b.ring.level = displaySocInt
        b.ring.charging = charging
        b.segments.level = displaySocInt
        b.segments.current = info.current
        b.styled.level = displaySocInt
        b.styled.current = info.current
        val socText = (if (offlineEst) "~" else "") + formatSoc(displaySoc)
        b.tvSoc.text = com.vanaccess.bms.text.Bidi.ltr(socText)
        b.tvSoc.setTextColor(b.gauge.colorFor(displaySocInt))

        val (stateTxt, stateCol) = when {
            regen -> R.string.st_regen to cGreen
            charging -> R.string.st_charging to cGreen
            discharging -> R.string.st_discharging to cBlue
            else -> R.string.st_idle to cGrey
        }
        b.tvState.text = ctx.getString(stateTxt)
        b.tvState.background = pill(stateCol)

        // Time estimate from capacity and current
        val hours = when {
            charging && info.fullCapacity > info.remainCapacity -> (info.fullCapacity - info.remainCapacity) / info.current
            discharging && info.remainCapacity > 0 -> info.remainCapacity / abs(info.current)
            else -> null
        }
        fun dur(h: Double) = com.vanaccess.bms.ui.Fmt.dur(ctx, h * 3600)
        val R1 = com.vanaccess.bms.reports.SessionRecorder
        val chargeEta = if (charging) com.vanaccess.bms.reports.ChargePredictor.predict(info.soc, info.fullCapacity, info.current,
            R1.chargeLearn, R1.chargeWatch, info.remainCapacity, if (prefs.knownOvMv > 0) prefs.knownOvMv / 1000.0 else 99.0,
            if (prefs.alarmHighEnabled) prefs.alarmHighSoc else 0) else null
        b.tvTimeLeft.text = if (offlineEst) {
            val lastBms = "Dernier BMS : ${formatSoc(baseSoc)}"
            if (estCharging && displaySoc < 99.95) {
                val remainH = ((100.0 - displaySoc) / 100.0 * capAh) / info.current
                "$lastBms\n${com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_100, dur(remainH))}"
            } else {
                lastBms
            }
        } else when {
            // Last minutes before the protection cuts the charge
            chargeEta?.kind == com.vanaccess.bms.reports.ChargePredictor.Kind.CUT_SOON ->
                if (chargeEta.hours < 2 / 60.0) com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_cut_now, chargeEta.cell)
                else com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_cut_soon, Math.ceil(chargeEta.hours * 60).toInt(), chargeEta.cell)
            // Charging: time to the next level (the limit set, then 80 %, 90 %) and to the end
            chargeEta != null -> listOfNotNull(
                chargeEta.step?.let { st -> chargeEta.stepH?.let { com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_step, st, dur(it)) } },
                if (chargeEta.kind == com.vanaccess.bms.reports.ChargePredictor.Kind.CUT)
                    (if (chargeEta.hours < 3 / 60.0) ctx.getString(R.string.eta_end_soon)
                     else com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_end, dur(chargeEta.hours)))
                else com.vanaccess.bms.ui.Fmt.str(ctx, R.string.eta_100, dur(chargeEta.hours))).let { com.vanaccess.bms.text.Bidi.joinAll(it) }
            else -> hours?.takeIf { it in 0.0..500.0 }?.let { h ->
                ctx.getString(if (charging) R.string.time_to_full else R.string.time_to_empty, dur(h))
            } ?: ""
        }

        // Metric tiles
        val delta = if (lastCells.size > 1) ((lastCells.max() - lastCells.min()) * 1000).toInt() else null
        val sign = if (charging) "+" else if (discharging) "−" else ""
        metric(b.gridMetrics, "v", R.string.m_voltage, fmt("%.2f V", info.packVoltage))
        metric(b.gridMetrics, "i", R.string.m_current, fmt("%s%.1f A", sign, abs(info.current)),
            if (charging) cGreen else if (discharging) cBlue else null)
        metric(b.gridMetrics, "p", R.string.m_power, fmt("%.0f W", abs(info.powerWatts)))
        metric(b.gridMetrics, "d", R.string.m_delta, delta?.let { "$it mV" } ?: "—",
            delta?.let { deltaColor(it) })
        renderVehicleTiles(info)

        // Capacity
        b.progressCapacity.setIndicatorColor(b.gauge.colorFor(displaySocInt))
        b.progressCapacity.progress = displaySocInt
        b.rowsCapacity.removeAllViews()
        if (info.fullCapacity > 0) {
            val remainTxt = (if (offlineEst) "~" else "") + fmt("%.1f Ah", displayRemainAh)
            row(b.rowsCapacity, ctx.getString(R.string.cap_remaining), remainTxt)
            row(b.rowsCapacity, ctx.getString(R.string.cap_full), fmt("%.1f Ah", info.fullCapacity))
        }
        row(b.rowsCapacity, ctx.getString(R.string.cap_cycles), "${info.cycleCount}")
        com.vanaccess.bms.reports.Advisor.cyclesLeft(info.cycleCount, prefs.ratedCycles, limits)?.let { (left, rated) ->
            row(b.rowsCapacity, ctx.getString(R.string.cycles_left), com.vanaccess.bms.ui.Fmt.str(ctx, R.string.cycles_left_val, left, rated))
        }
        info.sohReported?.let { row(b.rowsCapacity, ctx.getString(R.string.cap_soh), "$it%") }

        // Temperatures: cell probes then MOS probes
        b.gridTemps.removeAllViews()
        val mos = info.mosTemperatures
        info.temperatures.forEachIndexed { i, t ->
            addTile(b.gridTemps, com.vanaccess.bms.ui.Fmt.str(ctx, R.string.t_cell, i + 1), temp(t), tempColor(t), small = true)
        }
        mos.forEachIndexed { i, t ->
            addTile(b.gridTemps, com.vanaccess.bms.ui.Fmt.str(ctx, R.string.t_mos, i + 1), temp(t), tempColor(t), small = true)
        }

        // Status pills
        b.gridStatus.removeAllViews()
        statusTile(R.string.s_charge_mos, info.chargeFetOn)
        statusTile(R.string.s_discharge_mos, info.dischargeFetOn)
        val balancing = (0 until 32).filter { (info.balanceBits shr it) and 1L != 0L }
        statusTile(R.string.s_balancing, balancing.isNotEmpty())
        info.heating?.let { statusTile(R.string.s_heating, it) }

        renderRecs(info)

        // Alerts
        b.boxAlerts.removeAllViews()
        val alerts = info.protectionFlags.map { L10n.t(ctx, it.name) }
        if (alerts.isEmpty()) {
            b.boxAlerts.addView(label(ctx.getString(R.string.no_alerts), cGreen, 14f, bold = true))
        } else alerts.forEach { a ->
            b.boxAlerts.addView(label("⚠ $a", cRed, 14f, bold = true).apply { setPadding(0, (3 * dp).toInt(), 0, (3 * dp).toInt()) })
        }
    }

    private var restSince = 0L
    private var limits = com.vanaccess.bms.reports.BmsLimits()
    private var lastChargeByProtection = false

    /** Live recommendations from the Advisor, using this battery's own BMS limits. */
    private fun renderRecs(info: BmsBasicInfo) {
        val now = System.currentTimeMillis()
        if (abs(info.current) < 1.0) { if (restSince == 0L) restSince = now } else restSince = 0L
        val x = com.vanaccess.bms.reports.Advisor.Live(
            soc = info.soc, current = info.current, cells = lastCells,
            cellTemps = info.temperatures, mosTemps = info.mosTemperatures,
            restSeconds = if (restSince == 0L) 0.0 else (now - restSince) / 1000.0,
            loadCurrentA = prefs.vehicle.loadCurrentA,
            restDeltaMv = prefs.alarmDeltaRestMv, loadDeltaMv = prefs.alarmDeltaLoadMv,
            lastChargeEndedByProtection = lastChargeByProtection,
            chargerAdviceV = com.vanaccess.bms.ui.AdviceText.chargerAdviceV(ctx),
        )
        val recs = com.vanaccess.bms.reports.Advisor.live(x, limits)
        b.boxRecs.removeAllViews()
        recs.forEach { r ->
            b.boxRecs.addView(label(com.vanaccess.bms.ui.AdviceText.icon(r.level) + " " +
                com.vanaccess.bms.ui.AdviceText.text(ctx, r), com.vanaccess.bms.ui.AdviceText.color(r.level), 14f,
                bold = r.level == com.vanaccess.bms.reports.Advisor.Level.CRITICAL).apply {
                setPadding(0, (3 * dp).toInt(), 0, (3 * dp).toInt())
            })
        }
    }

    private fun refreshAdviceContext() {
        val ctx0 = ctx
        kotlin.concurrent.thread {
            val lim = com.vanaccess.bms.ui.AdviceText.limits(ctx0)
            val last = com.vanaccess.bms.reports.ReportStore.get(ctx0)
                .list(com.vanaccess.bms.reports.Session.TYPE_CHARGE, 1).firstOrNull()
            fragment.activity?.runOnUiThread {
                limits = lim
                lastChargeByProtection = last?.b("ended_by_protection") == true
            }
        }
    }

    /** Range and speed tiles for vehicle profiles. */
    private fun renderVehicleTiles(info: BmsBasicInfo) {
        val v = prefs.vehicle
        if (!v.mobile) return
        val cells = prefs.bmsCellCount.takeIf { it > 0 } ?: lastCells.size
        val remainAh = lastEstRemainAh ?: if (info.remainCapacity > 0) info.remainCapacity else info.soc / 100.0 * info.fullCapacity
        val r = if (!learnedReady && prefs.consumptionWhKm <= 0) null else com.vanaccess.bms.reports.RangeEstimator.estimate(
            remainAh, info.fullCapacity, info.packVoltage, cells, com.vanaccess.bms.reports.BatteryModel.nominalCell(prefs.chemistry),
            prefs.consumptionWhKm.toDouble(), learned, v.defaultWhPerKm, info.temperatures.minOrNull())
        lastRange = r
        metric(b.gridMetrics, "r", R.string.m_range_i, r?.let { fmt("≈ %.0f km", it.km) } ?: "—", cGreen)
        // Tap the range tile for how it is calculated, with the live numbers
        (metricViews["r"]?.parent?.parent as? View)?.setOnClickListener { showRangeInfo() }
        val sp = com.vanaccess.bms.reports.SessionRecorder.liveSpeedKmh.value
        metric(b.gridMetrics, "s", R.string.m_speed, sp?.let { fmt("%.0f km/h", it) } ?: "—", corner = satView)
        (metricViews["s"]?.parent?.parent as? View)?.setOnClickListener { showSatelliteInfo() }
        watchSatellites()
        if (reachBtn.parent == null) (b.gridMetrics.parent as? LinearLayout)?.let { p ->
            p.addView(reachBtn, p.indexOfChild(b.gridMetrics) + 1, LinearLayout.LayoutParams(-1, -2).apply { val m = (4 * dp).toInt(); setMargins(m, m, m, m) })
        }
    }

    // ── Satellites, in the corner of the speed tile ──────────────────────────

    private var inFront = false
    private var livePage = true
    private val satellites = Satellites(ctx) { drawSatellites() }
    private val satView = label("—", cGrey, 11f, bold = true).apply {
        compoundDrawablePadding = (3 * dp).toInt(); gravity = Gravity.CENTER_VERTICAL
    }
    private val satIcon = androidx.core.content.ContextCompat.getDrawable(ctx, R.drawable.ic_satellite)!!.mutate()
        .apply { val s = (13 * dp).toInt(); setBounds(0, 0, s, s) }

    private fun watchSatellites() {
        val i = lastInfo
        satellites.watch(inFront && livePage && prefs.vehicle.mobile && prefs.tripsEnabled &&
            BleService.connectionState.value == BleService.ConnectionState.CONNECTED && i != null &&
            (i.current <= 0.1 || com.vanaccess.bms.reports.SessionRecorder.regen(i.current)))
        drawSatellites()
    }

    private fun satColor() = when (satellites.state) {
        Satellites.State.FIXED -> cGreen; Satellites.State.SEARCHING -> cOrange
        Satellites.State.OFF, Satellites.State.NO_PERMISSION -> cRed; Satellites.State.IDLE -> cGrey
    }

    /** Green and how many hold the position; orange while looking; red when the phone gives none. */
    private fun drawSatellites() {
        val c = satColor()
        satIcon.setTint(c)
        satView.setCompoundDrawablesRelative(satIcon, null, null, null)
        satView.text = when (satellites.state) {
            Satellites.State.FIXED, Satellites.State.SEARCHING -> com.vanaccess.bms.text.Bidi.ltr("${satellites.used}/${satellites.seen}")
            Satellites.State.OFF, Satellites.State.NO_PERMISSION -> "✕"; Satellites.State.IDLE -> "—"
        }
        satView.setTextColor(c)
        satView.contentDescription = ctx.getString(satText())
    }

    private fun satText() = when (satellites.state) {
        Satellites.State.FIXED -> R.string.sat_fixed; Satellites.State.SEARCHING -> R.string.sat_searching
        Satellites.State.OFF -> R.string.gps_off_banner; Satellites.State.NO_PERMISSION -> R.string.gps_perm_banner
        Satellites.State.IDLE -> R.string.sat_idle
    }

    private fun showSatelliteInfo() {
        val on = satellites.state == Satellites.State.FIXED || satellites.state == Satellites.State.SEARCHING
        val msg = ctx.getString(satText()) + (if (on) "\n\n" + com.vanaccess.bms.ui.Fmt.str(ctx, R.string.sat_counts, satellites.used, satellites.seen) else "") +
            (satellites.accuracyM?.takeIf { on }?.let { "\n" + com.vanaccess.bms.ui.Fmt.str(ctx, R.string.sat_accuracy, it) } ?: "")
        com.vanaccess.bms.ui.AppDialog.info(ctx, ctx.getString(R.string.sat_title), msg)
    }

    // ── Will I make it ───────────────────────────────────────────────────────

    private val reachBtn by lazy {
        label("🏁  " + ctx.getString(R.string.reach_title), Color.WHITE, 15f, bold = true, center = true).apply {
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 16 * dp; setColor(Color.parseColor("#1F2E4A")); setStroke((1 * dp).toInt(), Color.parseColor("#2A6FB8")) }
            isClickable = true; isFocusable = true
            setOnClickListener { askReach() }
        }
    }

    private fun askReach() {
        val addr = prefs.selectedDeviceAddress
        kotlin.concurrent.thread {
            val speed = runCatching { com.vanaccess.bms.reports.Reach.speed(prefs.vehicleType, com.vanaccess.bms.reports.ReportStore.get(ctx)
                .list(com.vanaccess.bms.reports.Session.TYPE_TRIP, 100, addr)) }.getOrNull()
            fragment.activity?.runOnUiThread {
                if (fragment.view != null) ReachDialog.show(ctx, prefs, lastRange, lastInfo?.fullCapacity ?: 0.0, speed,
                    BleService.connectionState.value == BleService.ConnectionState.CONNECTED)
            }
        }
    }

    private fun showRangeInfo() {
        val r = lastRange
        val msg = if (r == null) ctx.getString(R.string.range_info_none) else {
            val basis = when (r.basis) {
                com.vanaccess.bms.reports.RangeEstimator.Basis.USER -> ctx.getString(R.string.range_basis_user)
                com.vanaccess.bms.reports.RangeEstimator.Basis.LEARNED -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.range_basis_learned_km, r.learnedKm)
                com.vanaccess.bms.reports.RangeEstimator.Basis.DEFAULT -> ctx.getString(R.string.range_basis_type,
                    ctx.getString(prefs.vehicle.labelRes), com.vanaccess.bms.reports.RangeEstimator.MIN_LEARN_KM)
            }
            ctx.getString(R.string.range_info_body,
                r.remainAh, r.reserveAh, com.vanaccess.bms.reports.RangeEstimator.RESERVE_PCT, r.nominalV,
                r.usableWh, r.whPerKm, basis, r.km)
        }
        val cold = r?.takeIf { it.tempFactor < 0.999 && it.tempC != null }
            ?.let { com.vanaccess.bms.ui.Fmt.str(ctx, R.string.range_cold, it.tempC, (it.tempFactor * 100).toInt()) } ?: ""
        com.vanaccess.bms.ui.AppDialog.info(ctx, ctx.getString(R.string.range_info_title), msg + cold)
    }

    private fun refreshLearned() {
        val ctx0 = ctx
        val addr = prefs.selectedDeviceAddress
        learned = prefs.learnedUse; learnedReady = learned != null
        kotlin.concurrent.thread {
            val l = com.vanaccess.bms.reports.ReportStore.get(ctx0).learnedConsumption(addr)
            fragment.activity?.runOnUiThread {
                if (fragment.view == null || addr != prefs.selectedDeviceAddress) return@runOnUiThread
                learned = l; learnedReady = true; prefs.learnedUse = l
                // Out of reach no new reading comes to correct the range: draw it again now
                lastInfo?.let { renderVehicleTiles(it) }
            }
        }
    }

    /** Cell difference against this battery's own alarm value. */
    private fun deltaColor(mv: Int): Int {
        val limit = prefs.alarmDeltaRestMv
        return if (mv >= limit * 1.6) cRed else if (mv >= limit * 0.8) cOrange else cGreen
    }

    private fun renderBanner() {
        val R0 = com.vanaccess.bms.reports.SessionRecorder
        val trip = R0.activeTrip.value
        val chg = R0.activeCharge.value
        val dis = R0.activeDischarge.value
        val time = java.text.SimpleDateFormat("HH:mm", Locale.US)
        val (txt, col) = when {
            trip == null && chg == null && R0.standbyLive.value != null -> R0.standbyLive.value!!.let { sb ->
                com.vanaccess.bms.ui.Fmt.str(ctx, R.string.standby_live, time.format(java.util.Date(sb.sinceMs)), "\u2066" + fmt("%.1f A", sb.amps) + "\u2069") } to cOrange
            trip != null -> ctx.getString(R.string.live_trip,
                "\u2066" + fmt("%.2f km", trip.distanceKm) + "\u2069", trip.wh) +
                (if (trip.regenWh >= 0.5) com.vanaccess.bms.text.Bidi.SEP + "♻ \u2066" + fmt("%.1f Wh", trip.regenWh) + "\u2069" else "") to cBlue
            chg != null -> ctx.getString(if (chg.stopped) R.string.live_charge_stopped else R.string.live_charge,
                time.format(java.util.Date(chg.startMs)), chg.ah) to cGreen
            dis != null -> ctx.getString(R.string.live_discharge,
                time.format(java.util.Date(dis.startMs)), dis.ah) to cOrange
            else -> null to cGrey
        }
        b.boxSessionBanner.visibility = if (txt == null) View.GONE else View.VISIBLE
        b.tvSessionBanner.text = txt
        b.btnEndTrip.visibility = if (trip != null) View.VISIBLE else View.GONE
        b.btnEndTrip.setOnClickListener {
            com.vanaccess.bms.ui.AppDialog.show(ctx, ctx.getString(R.string.end_trip_q), message = ctx.getString(R.string.end_trip_msg),
                buttons = listOf(
                    com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.btn_cancel), com.vanaccess.bms.ui.AppDialog.GREEN),
                    com.vanaccess.bms.ui.AppDialog.Btn(ctx.getString(R.string.end_trip), com.vanaccess.bms.ui.AppDialog.RED) {
                        (fragment.activity as? MainActivity)?.getBleService()?.endTripNow()
                    },
                ))
        }
        b.boxSessionBanner.background = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(Color.argb(0x33, Color.red(col), Color.green(col), Color.blue(col)))
            setStroke((1 * dp).toInt(), col)
        }
    }

    private fun tempColor(t: Double) = when {
        t < 0 -> cBlue; t <= 40 -> cGreen; t <= 55 -> cOrange; else -> cRed
    }

    private fun statusTile(labelRes: Int, on: Boolean) {
        addTile(b.gridStatus, ctx.getString(labelRes),
            ctx.getString(if (on) R.string.on else R.string.off), if (on) cGreen else cGrey, small = true)
    }

    // ── Cells ────────────────────────────────────────────────────────────────

    private fun renderCells(cells: List<Double>) {
        val maxV = cells.max(); val minV = cells.min()
        val iMax = cells.indexOf(maxV); val iMin = cells.indexOf(minV)
        val avg = cells.average()
        b.gridCellSummary.removeAllViews()
        addTile(b.gridCellSummary, ctx.getString(R.string.cell_max) + " #${iMax + 1}", fmt("%.3f V", maxV), cRed)
        addTile(b.gridCellSummary, ctx.getString(R.string.cell_min) + " #${iMin + 1}", fmt("%.3f V", minV), cBlue)
        addTile(b.gridCellSummary, ctx.getString(R.string.cell_avg), fmt("%.3f V", avg), null)
        val delta = ((maxV - minV) * 1000).toInt()
        addTile(b.gridCellSummary, ctx.getString(R.string.cell_delta), "$delta mV",
            deltaColor(delta))

        b.tvCellsTitle.text = com.vanaccess.bms.ui.Fmt.str(ctx, R.string.cells_count, cells.size)
        val bal = lastInfo?.balanceBits ?: 0L
        b.gridCells.removeAllViews()
        cells.forEachIndexed { i, v ->
            val border = when (i) { iMax -> cRed; iMin -> cBlue; else -> Color.TRANSPARENT }
            val balancing = (bal shr i) and 1L != 0L
            val tile = cellTile("#${i + 1}" + if (balancing) " ⚖" else "", fmt("%d", (v * 1000).toInt()), border)
            b.gridCells.addView(tile, gridParams())
        }
        updateChart(cells, avg)
    }

    /** What the recorded trips say about the lowest cell. */
    private var tripCell: com.vanaccess.bms.reports.CellTracker.TripCell? = null

    private fun refreshTripCell() {
        kotlin.concurrent.thread {
            val t = runCatching { com.vanaccess.bms.reports.CellTracker.fromTrips(com.vanaccess.bms.reports.ReportStore.get(ctx)
                .list(com.vanaccess.bms.reports.Session.TYPE_TRIP, 30, prefs.selectedDeviceAddress)) }.getOrNull()
            fragment.activity?.runOnUiThread { tripCell = t; if (fragment.view != null) BleService.cellStats.value?.let { renderCellTrend(it) } }
        }
    }

    /** Cells over time: under load and at rest apart (CellTracker via BleService), and the recorded trips. */
    private fun renderCellTrend(r: com.vanaccess.bms.reports.CellTracker.Report) {
        val box = b.boxCellTrend
        box.removeAllViews()
        fun line(t: String, color: Int, bold: Boolean = false, top: Int = 3) =
            box.addView(label(t, color, 13f, bold = bold).apply { setPadding(0, (top * dp).toInt(), 0, (3 * dp).toInt()) })
        fun rows(title: Int, l: List<com.vanaccess.bms.reports.CellTracker.Row>, marked: Int?) {
            line(ctx.getString(title), cGrey, true, 6)
            if (l.isEmpty()) line(ctx.getString(R.string.cell_trend_none), cGrey)
            l.forEach { w ->
                line(com.vanaccess.bms.text.Bidi.join(com.vanaccess.bms.ui.Fmt.str(ctx, R.string.cell_trend_mv, w.cell, w.mv),
                    w.lowestPct?.let { com.vanaccess.bms.ui.Fmt.str(ctx, R.string.cell_trend_pct, it) }),
                    if (w.cell == marked) cOrange else Color.WHITE, w.cell == marked)
            }
        }
        rows(R.string.cell_trend_under_load, r.load, r.loadCell)
        rows(R.string.cell_trend_at_rest, r.rest, r.restCell)
        val trips = tripCell
        trips?.cell?.let { line(com.vanaccess.bms.ui.Fmt.str(ctx, R.string.cell_trend_trips, it, trips.times, trips.of), Color.WHITE, false, 8) }

        // The verdict: how serious, on what facts, and what to do
        val lim = com.vanaccess.bms.ui.AdviceText.limits(ctx)
        val v = com.vanaccess.bms.reports.CellVerdict.of(r, trips, prefs.alarmDeltaLoadMv, prefs.alarmDeltaRestMv, lim.cellUvMv)
        val (head, todo, color) = when (v.level) {
            CellLevel.UNKNOWN -> return
            CellLevel.NORMAL -> Triple(R.string.verdict_normal, R.string.verdict_normal_do, cGreen)
            CellLevel.ACCEPTABLE -> Triple(R.string.verdict_acceptable, R.string.verdict_acceptable_do, cBlue)
            CellLevel.CHECK -> Triple(R.string.verdict_check, R.string.verdict_check_do, cOrange)
            CellLevel.DANGER -> Triple(R.string.verdict_danger, R.string.verdict_danger_do, cRed)
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp; setColor(Color.argb(0x26, Color.red(color), Color.green(color), Color.blue(color)))
                setStroke((1 * dp).toInt(), color)
            }
        }
        card.addView(label(ctx.getString(head) + (v.cell?.let { " — " + com.vanaccess.bms.ui.Fmt.str(ctx, R.string.verdict_cell, it) } ?: ""), color, 15f, bold = true))
        v.why.forEach { w ->
            val t = when (w) {
                CellWhy.LOAD_SMALL -> ctx.getString(R.string.why_load_small)
                CellWhy.LOAD_LARGE -> ctx.getString(R.string.why_load_large)
                CellWhy.LOAD_HUGE -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_load_huge, prefs.alarmDeltaLoadMv)
                CellWhy.REST_FINE -> ctx.getString(R.string.why_rest_fine)
                CellWhy.REST_SLIGHT -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_rest_slight, -(v.restSlightMv ?: 0.0))
                CellWhy.REST_LOW -> ctx.getString(R.string.why_rest_low)
                CellWhy.REST_FAR -> ctx.getString(R.string.why_rest_far)
                CellWhy.PEAK_OVER_ALARM -> trips?.peakA?.let { a -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_peak, trips.peakMv, a, prefs.alarmDeltaLoadMv) }
                    ?: com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_peak_mv, trips?.peakMv ?: 0, prefs.alarmDeltaLoadMv)
                CellWhy.MARGIN_OK -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_margin_ok, trips?.minV ?: 0.0, (lim.cellUvMv ?: 0) / 1000.0)
                CellWhy.MARGIN_THIN -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.why_margin_thin, trips?.minV ?: 0.0, (lim.cellUvMv ?: 0) / 1000.0)
            }
            card.addView(label("• $t", Color.WHITE, 13f).apply { setPadding(0, (3 * dp).toInt(), 0, 0) })
        }
        card.addView(label(ctx.getString(todo), color, 13f, bold = true).apply { setPadding(0, (6 * dp).toInt(), 0, 0) })
        box.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (10 * dp).toInt() })
    }

    private fun cellTile(title: String, mv: String, border: Int): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(cTile)
                setStroke((2 * dp).toInt(), border)
            }
        }
        box.addView(label(title, cGrey, 11f, center = true))
        box.addView(label(mv, Color.WHITE, 16f, bold = true, center = true))
        box.addView(label("mV", cGrey, 10f, center = true))
        return box
    }

    private fun setupChart() {
        b.chartCells.apply {
            description.isEnabled = false
            legend.isEnabled = false
            setTouchEnabled(false)
            setDrawValueAboveBar(true)
            axisRight.isEnabled = false
            axisLeft.textColor = cGrey
            axisLeft.gridColor = Color.parseColor("#22FFFFFF")
            axisLeft.setDrawZeroLine(true)
            axisLeft.zeroLineColor = Color.parseColor("#66FFFFFF")
            xAxis.position = XAxis.XAxisPosition.BOTTOM
            xAxis.textColor = cGrey
            xAxis.textSize = 9f
            xAxis.setDrawGridLines(false)
            xAxis.granularity = 1f
            setNoDataText(ctx.getString(R.string.chart_no_data))
            setNoDataTextColor(cGrey)
        }
    }

    private fun updateChart(cells: List<Double>, avg: Double) {
        val dev = cells.map { ((it - avg) * 1000).toFloat() }
        val entries = dev.mapIndexed { i, d -> BarEntry((i + 1).toFloat(), d) }
        val set = BarDataSet(entries, "").apply {
            colors = dev.map { if (it >= 0) cOrange else cBlue }
            setDrawValues(false)
        }
        val lim = max(5f, dev.maxOf { abs(it) } * 1.2f)
        b.chartCells.axisLeft.axisMinimum = -lim
        b.chartCells.axisLeft.axisMaximum = lim
        b.chartCells.xAxis.labelCount = minOf(cells.size, 12)
        b.chartCells.xAxis.valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float) = value.toInt().toString()
        }
        b.chartCells.data = BarData(set).apply { barWidth = 0.7f }
        b.chartCells.invalidate()
    }

    // ── Info + params ────────────────────────────────────────────────────────

    private var signalValue: TextView? = null

    /** "-62 dBm • good": only while connected. */
    private fun showSignal() {
        val v = signalValue ?: return
        val dbm = BleService.signalDbm.value?.takeIf { BleService.connectionState.value == BleService.ConnectionState.CONNECTED }
        if (dbm == null) { v.text = "—"; v.setTextColor(Color.WHITE); return }
        val (word, color) = com.vanaccess.bms.ui.Fmt.signal(dbm)
        v.text = com.vanaccess.bms.text.Bidi.join("$dbm dBm", ctx.getString(word))
        v.setTextColor(Color.parseColor(color))
    }

    private fun renderInfo() {
        val box = b.boxInfo
        box.removeAllViews()
        val d = BleService.deviceDetails.value ?: emptyMap()
        val rows = mutableListOf<Pair<Int, String>>()
        d[DetailKey.MODEL]?.let { rows += R.string.info_model to it }
        d[DetailKey.HW]?.let { rows += R.string.info_hw to it }
        d[DetailKey.SW]?.let { rows += R.string.info_sw to it }
        d[DetailKey.SERIAL]?.let { rows += R.string.info_serial to it }
        d[DetailKey.PACK_NAME]?.takeIf { it.isNotBlank() }?.let { rows += R.string.info_pack_name to it }
        d[DetailKey.PACK_SERIAL]?.let { rows += R.string.info_pack_serial to it }
        d[DetailKey.CLOCK]?.let { rows += R.string.info_clock to it }
        if (d[DetailKey.MODEL] == null) BleService.hardwareInfo.value?.hardwareVersion?.takeIf { it.isNotBlank() }
            ?.let { rows += R.string.info_hw to it }
        if (lastCells.isNotEmpty()) rows += R.string.info_cells to "${lastCells.size}"
        prefs.selectedDeviceAddress?.let { rows += R.string.info_mac to it }
        val proto = prefs.batteryType?.let { BmsDrivers.byId(it)?.displayName } ?: BleService.activeDriverName.value
        proto?.let { rows += R.string.info_protocol to it }

        val dev = card(box, ctx.getString(R.string.info_device))
        rows.forEach { (k, v) -> row(dev, ctx.getString(k), v, selectable = true) }
        signalValue = row(dev, ctx.getString(R.string.info_signal), "—")
        showSignal()

        val features = BleService.activeFeatures.value ?: emptySet()
        if (Feature.PARAMS in features) {
            val params: List<ParamItem>? = BleService.bmsParams.value
            box.addView(label(ctx.getString(R.string.params_title), Color.WHITE, 15f, bold = true).apply {
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), 0, (8 * dp).toInt())
            })
            if (params == null) {
                box.addView(label(ctx.getString(R.string.params_loading), cGrey, 13f))
            } else params.groupBy { it.group }.forEach { (g, items) ->
                val c = card(box, L10n.t(ctx, g))
                items.forEach { row(c, L10n.t(ctx, it.label), L10n.t(ctx, it.value)) }
            }
        }
    }

    // ── History ──────────────────────────────────────────────────────────────

    /** Last downloaded history kept on the phone (shown when nothing was downloaded this session). */
    private var cachedHistory: com.vanaccess.bms.reports.HistoryCache.Cached? = null

    private fun loadHistoryCache() {
        val ctx0 = ctx
        val addr = prefs.selectedDeviceAddress
        kotlin.concurrent.thread {
            val c = com.vanaccess.bms.reports.HistoryCache.load(ctx0, addr)
            fragment.activity?.runOnUiThread { cachedHistory = c; if (fragment.view != null) renderHistory() }
        }
    }

    private fun renderHistory() {
        val live = BleService.bmsHistory.value?.takeIf { it.isNotEmpty() || BleService.historyLoading.value == true }
        val loading = BleService.historyLoading.value == true
        val cached = cachedHistory
        val list = live ?: cached?.records
        b.progressHistory.visibility = if (loading) View.VISIBLE else View.GONE
        b.btnHistory.isEnabled = true
        b.btnHistory.text = ctx.getString(when {
            loading -> R.string.history_stop
            cached != null || live != null -> R.string.history_reload
            else -> R.string.history_load
        })
        b.btnHistory.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (loading) com.vanaccess.bms.ui.AppDialog.RED else Color.parseColor("#3A3F55"))
        b.btnHistory.setTextColor(Color.WHITE)
        val savedAt = cached?.let {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(java.util.Date(it.savedMs))
        }
        b.tvHistoryStatus.text = when {
            loading -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.history_loading, live?.size ?: 0)
            list == null -> ctx.getString(R.string.history_hint)
            list.isEmpty() -> ctx.getString(R.string.history_empty)
            live == null && savedAt != null -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.history_cached, list.size, "\u2066$savedAt\u2069")
            else -> com.vanaccess.bms.ui.Fmt.str(ctx, R.string.history_done, list.size)
        }
        // Newest first by the record's own timestamp (the BMS order is not guaranteed);
        // "yyyy-MM-dd HH:mm:ss" sorts correctly as text, and 2000-01-01 records sink to the bottom.
        historyAdapter.submit(list?.sortedByDescending { it.time } ?: emptyList())
    }

    private inner class HistoryAdapter : RecyclerView.Adapter<HistoryAdapter.VH>() {
        private var items = listOf<HistoryRecord>()
        inner class VH(val box: LinearLayout) : RecyclerView.ViewHolder(box)
        fun submit(l: List<HistoryRecord>) { items = l; notifyDataSetChanged() }
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply { cornerRadius = 14 * dp; setColor(Color.parseColor("#1E2130")) }
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = (8 * dp).toInt() }
            }
            return VH(box)
        }
        override fun onBindViewHolder(h: VH, pos: Int) {
            val r = items[pos]
            h.box.removeAllViews()
            val clockUnset = r.time.startsWith("2000-")
            h.box.addView(label(r.time + if (clockUnset) "  " + ctx.getString(R.string.history_clock_unset) else "", cGrey, 12f))
            // Charging/Discharging are the state at the moment of the event, not events themselves
            val states = r.events.filter { it == "Charging" || it == "Discharging" }
            val events = r.events - states.toSet()
            if (events.isEmpty()) {
                // The BMS logs an empty record when every protection flag has cleared again
                h.box.addView(label(ctx.getString(R.string.history_cleared), cGreen, 14f, bold = true))
            }
            events.forEach { e ->
                val col = if (e == "Cell overvoltage protection") cOrange else cRed
                h.box.addView(label("⚠ " + L10n.t(ctx, e), col, 14f, bold = true))
            }
            if (states.isNotEmpty()) h.box.addView(label(
                com.vanaccess.bms.ui.Fmt.str(ctx, R.string.history_state, com.vanaccess.bms.text.Bidi.joinAll(states.map { L10n.t(ctx, it) })), cBlue, 12f))
            // Isolate the LTR "82.45 V • 100%" so RTL layout does not reorder it
            if (r.extra.isNotBlank()) h.box.addView(label(com.vanaccess.bms.text.Bidi.value(r.extra), cGrey, 12f))
        }
    }

    // ── View helpers ─────────────────────────────────────────────────────────

    private fun pill(color: Int) = GradientDrawable().apply {
        cornerRadius = 50 * dp
        setColor(Color.argb(0x40, Color.red(color), Color.green(color), Color.blue(color)))
        setStroke((1 * dp).toInt(), color)
    }

    private fun label(t: String, color: Int, sizeSp: Float, bold: Boolean = false, center: Boolean = false) =
        TextView(ctx).apply {
            text = t; setTextColor(color); textSize = sizeSp
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (center) gravity = Gravity.CENTER
            textDirection = com.vanaccess.bms.ui.Fmt.dir(ctx)
        }

    private fun gridParams() = GridLayout.LayoutParams(
        GridLayout.spec(GridLayout.UNDEFINED, 1f), GridLayout.spec(GridLayout.UNDEFINED, 1f)
    ).apply {
        width = 0
        val m = (4 * dp).toInt(); setMargins(m, m, m, m)
    }

    private val metricViews = mutableMapOf<String, TextView>()

    // ── Live designs ─────────────────────────────────────────────────────────

    private val design: String get() = prefs.liveDesign
    private fun metricSize() = when (design) { "compact" -> 17f; "ride" -> 34f; else -> 22f }

    /**
     * Switch the Live tab look. classic = battery drawing (default); ring = circular gauge;
     * segments = battery of coloured bars whose top bar pulses with the current;
     * compact = dense, three columns, no drawing; ride = very large numbers, detail cards hidden.
     */
    private fun applyDesign() {
        val d = design
        b.gauge.visibility = if (d == "classic") View.VISIBLE else View.GONE
        b.ring.visibility = if (d == "ring") View.VISIBLE else View.GONE
        b.segments.visibility = if (d == "segments") View.VISIBLE else View.GONE
        val styled = d in StyledGaugeView.STYLES
        b.styled.visibility = if (styled) View.VISIBLE else View.GONE
        if (styled) {
            b.styled.style = d
            val (wDp, hDp) = when (d) { "horizontal" -> 150 to 70; "arc" -> 160 to 140; else -> 84 to 150 }
            b.styled.layoutParams = b.styled.layoutParams.apply { width = (wDp * dp).toInt(); height = (hDp * dp).toInt() }
        }
        b.tvSoc.visibility = if (d == "ring") View.GONE else View.VISIBLE
        b.tvSocLabel.visibility = if (d == "ring") View.GONE else View.VISIBLE
        b.tvSoc.textSize = when (d) { "compact" -> 38f; "ride" -> 84f; else -> 52f }
        val landscape = ctx.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        b.gridMetrics.columnCount = when {
            d == "compact" -> 3
            d == "ride" && landscape -> 4      // handlebar mount: one row of big numbers
            landscape -> 3
            else -> 2
        }
        if (d == "ride" && landscape) b.tvSoc.textSize = 64f
        val details = d != "ride"
        listOf(b.boxCapacity.parent, b.gridTemps.parent?.parent, b.gridStatus.parent?.parent).forEach {
            (it as? View)?.visibility = if (details) View.VISIBLE else View.GONE
        }
        metricViews.values.forEach { it.textSize = metricSize() }
    }

    /** Large metric tile kept across updates (no re-inflation every second). */
    private fun metric(grid: GridLayout, key: String, labelRes: Int, value: String, color: Int? = null, corner: TextView? = null) {
        val tv = metricViews[key] ?: run {
            val card = MaterialCardView(ctx).apply {
                setCardBackgroundColor(Color.parseColor("#1E2130"))
                radius = 18 * dp
                cardElevation = 0f
                strokeWidth = 0
            }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            }
            if (corner == null) col.addView(label(ctx.getString(labelRes), cGrey, 12f))
            else col.addView(LinearLayout(ctx).apply {
                // On the title's own line: the tile keeps its size
                gravity = Gravity.CENTER_VERTICAL
                addView(label(ctx.getString(labelRes), cGrey, 12f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                (corner.parent as? ViewGroup)?.removeView(corner)
                addView(corner)
            })
            val v = label(value, Color.WHITE, metricSize(), bold = true)
            col.addView(v)
            card.addView(col)
            grid.addView(card, gridParams())
            metricViews[key] = v
            v
        }
        tv.text = com.vanaccess.bms.text.Bidi.value(value)
        tv.setTextColor(color ?: Color.WHITE)
    }

    private fun addTile(grid: GridLayout, title: String, value: String, color: Int?, small: Boolean = false) {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply { cornerRadius = 14 * dp; setColor(if (small) cTile else Color.parseColor("#1E2130")) }
        }
        box.addView(label(title, cGrey, 12f))
        box.addView(label(com.vanaccess.bms.text.Bidi.value(value), color ?: Color.WHITE, if (small) 17f else 20f, bold = true))
        grid.addView(box, gridParams())
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val card = MaterialCardView(ctx).apply {
            setCardBackgroundColor(Color.parseColor("#1E2130"))
            radius = 18 * dp
            cardElevation = 0f
            strokeWidth = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = (10 * dp).toInt() }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
        }
        col.addView(label(title, Color.WHITE, 15f, bold = true).apply { setPadding(0, 0, 0, (6 * dp).toInt()) })
        card.addView(col)
        parent.addView(card)
        return col
    }

    /** Label on the start side, value on the end side (works in RTL and LTR). */
    private fun row(parent: LinearLayout, k: String, v: String, selectable: Boolean = false): TextView {
        val value = label(com.vanaccess.bms.text.Bidi.value(v), Color.WHITE, 14f, bold = true).apply {
            // each part whole, the parts in the interface's order (core Bidi)
            setTextIsSelectable(selectable)
        }
        // Side by side only when both fit whole, else the value under the label (measured)
        parent.addView(LabelValueRow(ctx, label(k, cGrey, 13f), value).apply { setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt()) })
        return value
    }
}