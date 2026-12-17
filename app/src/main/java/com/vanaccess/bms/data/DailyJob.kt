// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.vanaccess.bms.R
import com.vanaccess.bms.reports.Maintenance
import com.vanaccess.bms.reports.ReportStore
import com.vanaccess.bms.reports.Session
import kotlin.concurrent.thread

/** A few times a day, also with the app closed and after a restart: automatic backup, maintenance that is due. */
class DailyJob : JobService() {
    companion object {
        private const val ID = 2301

        fun schedule(c: Context) = runCatching {
            val js = c.getSystemService(JobScheduler::class.java)
            if (js.getPendingJob(ID) == null) js.schedule(JobInfo.Builder(ID, ComponentName(c, DailyJob::class.java))
                .setPeriodic(8 * 3_600_000L).setPersisted(true).build())
        }

        /** Each battery's vehicle has its own maintenance book. */
        fun maintenance(c: Context) {
            val prefs = AppPreferences(c); val now = System.currentTimeMillis()
            (prefs.savedBatteries.map { it.address } + listOfNotNull(prefs.selectedDeviceAddress)).distinct().forEach { addr ->
                val book = prefs.maintenance(addr) ?: return@forEach
                val trips = ReportStore.get(c).list(Session.TYPE_TRIP, 5000, addr).map { it.startMs to it.d("distance_km") }
                val tell = Maintenance.toTell(Maintenance.due(book, trips, now), now)
                if (tell.isEmpty()) return@forEach
                prefs.setMaintenance(addr, Maintenance.told(book, tell, now))
                val name = prefs.savedBatteries.firstOrNull { it.address == addr }?.name
                com.vanaccess.bms.ui.AdviceText.notifyPlain(c, 30 + (addr.hashCode() and 0x7), com.vanaccess.bms.text.Bidi.join(c.getString(R.string.maint_due_title), name),
                    tell.joinToString("\n") { "🔧 " + com.vanaccess.bms.ui.battery.MaintenanceView.name(c, it.task.kind, it.task.name) })
            }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        thread {
            runCatching { maintenance(applicationContext) }
            runCatching { AutoBackup.ifDue(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
