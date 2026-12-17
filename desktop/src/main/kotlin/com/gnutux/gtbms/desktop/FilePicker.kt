// SPDX-License-Identifier: GPL-3.0-or-later
package com.gnutux.gtbms.desktop

import java.io.File
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

/**
 * Choosing a file with the desktop's own dialog: KDE's (kdialog), then GNOME's (zenity), then
 * Swing's. (AWT's FileDialog draws black on some desktops, Wayland especially.) Blocking: call it
 * off the interface thread.
 */
object FilePicker {
    fun open(title: String, vararg ext: String): File? {
        val home = System.getProperty("user.home")
        val all = ext.joinToString(" ") { "*.$it" }
        val kde = (System.getenv("XDG_CURRENT_DESKTOP") ?: "").contains("KDE", true)
        val tries = buildList {
            val k = listOf("kdialog", "--title", title, "--getopenfilename", home, all)
            val z = listOf("zenity", "--file-selection", "--title=$title", "--file-filter=$all")
            if (kde) { add(k); add(z) } else { add(z); add(k) }
        }
        ask(tries)?.let { (code, out) -> return if (code == 0 && out.isNotEmpty()) File(out) else null }   // chosen, or cancelled
        val ch = JFileChooser(home).apply { dialogTitle = title; fileFilter = FileNameExtensionFilter(all, *ext) }
        return if (ch.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) ch.selectedFile else null
    }

    /** A password in the desktop's own dialog; null = cancelled. */
    fun password(title: String): String? {
        ask(listOf(listOf("kdialog", "--title", "GT-BMS", "--password", title), listOf("zenity", "--password", "--title=$title")))
            ?.let { (code, out) -> return if (code == 0 && out.isNotEmpty()) out else null }
        val f = javax.swing.JPasswordField(24)
        return if (javax.swing.JOptionPane.showConfirmDialog(null, f, title, javax.swing.JOptionPane.OK_CANCEL_OPTION) == javax.swing.JOptionPane.OK_OPTION)
            String(f.password).ifEmpty { null } else null
    }

    /** The exit code and answer of the first of these dialogs that is installed. */
    private fun ask(tries: List<List<String>>): Pair<Int, String>? {
        for (cmd in tries) runCatching {
            val p = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val out = p.inputStream.bufferedReader().readText().trimEnd('\n', '\r')
            p.waitFor() to out
        }.getOrNull()?.let { return it }
        return null
    }
}
