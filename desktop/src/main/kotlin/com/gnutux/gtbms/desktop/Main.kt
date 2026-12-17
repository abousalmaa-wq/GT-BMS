// SPDX-License-Identifier: GPL-3.0-or-later
package com.gnutux.gtbms.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.skia.EncodedImageFormat
import java.io.File

fun main(args: Array<String>) {
    // Prints the version and exits (also used by the updater to try a new AppImage before using it)
    if ("--version" in args) { println("GT-BMS desktop " + Updater.current); System.exit(0) }
    if ("--update-check" in args) { Updater.check(); println(Updater.state.value); System.exit(0) }
    // Same update as the About page, from a terminal
    if ("--update" in args) {
        Updater.check(); (Updater.state.value as? Updater.State.Available)?.let { Updater.install(it.r) }
        println(Updater.state.value); System.exit(if (Updater.state.value is Updater.State.Failed) 1 else 0)
    }
    // Headless checks: --home DIR (own settings and reports), --sim-charge, --wait SECONDS, --snapshot out.png [--tab N]
    // Diagnostics: --ble-scan SECONDS lists the Bluetooth LE devices this computer sees, then exits
    args.indexOf("--ble-scan").takeIf { it >= 0 }?.let { i ->
        val r = runCatching { BlueZ.open().use { it.scan(args.getOrNull(i + 1)?.toIntOrNull() ?: 10) } }
        r.onSuccess { l -> println("${l.size} device(s)"); l.forEach { println("${it.address}  ${it.name}  ${it.rssi ?: "-"} dBm  connected=${it.connected}") } }
            .onFailure { println("Bluetooth: ${it.message ?: it}") }
        System.exit(if (r.isSuccess) 0 else 1)
    }
    val home = args.indexOf("--home").takeIf { it >= 0 }?.let { File(args[it + 1]) } ?: File(System.getProperty("user.home"))
    val monitor = Monitor(home)
    args.indexOf("--filter").takeIf { it >= 0 }?.let { ReportsMemory.filter = args[it + 1] }
    if ("--snapshot" in args) monitor.alarms.quiet = true
    args.indexOf("--import").takeIf { it >= 0 }?.let { println("imported " + monitor.importPhoneBackup(File(args[it + 1])) { System.getenv("GTBMS_BACKUP_PASSWORD") }) }
    if ("--sim-charge" in args) monitor.startChargeSim(args.indexOf("--speed").takeIf { it >= 0 }?.let { args[it + 1].toInt() } ?: 10,
        args.indexOf("--sim-soc").takeIf { it >= 0 }?.let { args[it + 1].toInt() } ?: 69)
    else if ("--snapshot" in args || "--replay" in args) monitor.startReplay(args.indexOf("--replay").takeIf { it >= 0 }?.let { File(args[it + 1]).readText() })
    // Otherwise what was used last: the battery over Bluetooth, the recording, or the last reading kept
    else when (monitor.settings.source) {
        "ble" -> monitor.startBattery()
        "sim" -> monitor.startReplay()
        else -> monitor.showLast()
    }
    if ("--snapshot" !in args) Thread { Updater.dailyCheck(monitor.settings) }.apply { isDaemon = true; start() }
    args.indexOf("--snapshot").takeIf { it >= 0 }?.let { i ->
        Thread.sleep((args.indexOf("--wait").takeIf { it >= 0 }?.let { args[it + 1].toLong() } ?: 3L) * 1000)
        snapshot(monitor, File(args[i + 1]), args.indexOf("--place").takeIf { it >= 0 }?.let { Place.valueOf(args[it + 1]) } ?: Place.LIVE,
            args.indexOf("--tab").takeIf { it >= 0 }?.let { args[it + 1].toInt() } ?: 0, args.indexOf("--section").takeIf { it >= 0 }?.let { args[it + 1] })
        monitor.stop(); System.exit(0)
    }
    application {
        val windowState = rememberWindowState(width = 1180.dp, height = 800.dp)
        Window(onCloseRequest = { monitor.stop(); exitApplication() }, title = "GT-BMS", icon = painterResource("icon.png"), state = windowState) {
            window.minimumSize = java.awt.Dimension(900, 640)
            App(monitor, onImport = {
                Thread {
                    val f = FilePicker.open(Tr["import"], "zip", "gtbms") ?: return@Thread
                    val msg = runCatching {
                        val n = monitor.importPhoneBackup(f) { FilePicker.password(Tr["importPassword"]) }
                        if (n < 0) return@Thread
                        String.format(java.util.Locale.US, Tr["imported"], n)
                    }.getOrElse { Tr[if (it is com.vanaccess.bms.data.Vault.WrongPassword) "importWrong" else "importFail"] }
                    monitor.log.add(Tr["import"], msg)
                    monitor.notice.value = msg
                }.apply { isDaemon = true; start() }
            })
        }
        // The ringing alarm: its own window in the middle of the screen, over the others, even with
        // GT-BMS minimised; closing it is not offered, only its buttons stop the alarm
        val ring by monitor.alarms.ring.collectAsState()
        ring?.let { r ->
            Window(onCloseRequest = {}, title = r.title, icon = painterResource("icon.png"), undecorated = true, transparent = true,
                alwaysOnTop = true, resizable = false, focusable = true,
                state = WindowState(position = WindowPosition(Alignment.Center), size = DpSize(660.dp, 560.dp))) {
                LaunchedEffect(r) { window.toFront(); window.requestFocus() }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { AlarmCard(r, monitor.alarms) }
            }
        }
    }
}

private fun snapshot(monitor: Monitor, out: File, place: Place, tab: Int, section: String?) {
    val scene = ImageComposeScene(1180, 800, Density(1f)) { App(monitor, place, tab, overlay = true, initialSection = section) }
    scene.render(0); val img = scene.render(1_000_000_000L)
    out.writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
    scene.close()
}
