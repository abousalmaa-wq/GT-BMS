// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.data

import android.content.Context
import android.net.Uri
import com.vanaccess.bms.reports.ReportStore
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full backup to move GT-BMS to another phone: one ZIP with the reports database (charges,
 * trips, tracks, levels) and every setting. Restoring replaces both.
 */
object Backup {
    private const val DB = "gt_bms_reports.db"
    private const val PREFS = "gt_bms_prefs"

    /** The whole backup as a ZIP. */
    fun bytes(ctx: Context): ByteArray {
        val store = ReportStore.get(ctx)
        // Closed (flushed to its file) and held while it is read: a trip being saved waits a moment
        val db = synchronized(store) { store.close(); ctx.getDatabasePath(DB).takeIf { it.exists() }?.readBytes() }
        val prefsFile = File(ctx.applicationInfo.dataDir, "shared_prefs/$PREFS.xml")
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(JSONObject().put("app", "GT-BMS").put("format", 1)
                .put("created", System.currentTimeMillis()).toString(2).toByteArray())
            zip.closeEntry()
            if (db != null) { zip.putNextEntry(ZipEntry(DB)); zip.write(db); zip.closeEntry() }
            if (prefsFile.exists()) { zip.putNextEntry(ZipEntry("$PREFS.xml")); prefsFile.inputStream().use { it.copyTo(zip) }; zip.closeEntry() }
        }
        return out.toByteArray()
    }

    fun export(ctx: Context, out: Uri) {
        val b = bytes(ctx)
        ctx.contentResolver.openOutputStream(out)?.use { it.write(b) } ?: error("cannot write")
    }

    fun read(ctx: Context, input: Uri): ByteArray = ctx.contentResolver.openInputStream(input)?.use { it.readBytes() } ?: error("cannot read")

    /** Restore a plain ZIP (an encrypted one is opened first, see [Vault]); the app must be restarted afterwards (see [restart]). */
    fun restore(ctx: Context, zipBytes: ByteArray) {
        var seenManifest = false
        var db: ByteArray? = null
        var prefsXml: ByteArray? = null
        ZipInputStream(zipBytes.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                when (e.name) {
                    "manifest.json" -> seenManifest = JSONObject(zip.readBytes().decodeToString()).optString("app") == "GT-BMS"
                    DB -> db = zip.readBytes()
                    "$PREFS.xml" -> prefsXml = zip.readBytes()
                }
            }
        }
        require(seenManifest) { "not a GT-BMS backup" }
        db?.let { bytes ->
            val store = ReportStore.get(ctx)
            synchronized(store) {
                store.close()
                val f = ctx.getDatabasePath(DB)
                f.parentFile?.mkdirs()
                listOf("-wal", "-shm", "-journal").forEach { File(f.path + it).delete() }
                f.writeBytes(bytes)
            }
        }
        prefsXml?.let { applyPrefs(ctx, it) }
    }

    /** Write the backed-up preferences through the editor (the live SharedPreferences is cached). */
    private fun applyPrefs(ctx: Context, xml: ByteArray) {
        val ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear()
        val p = android.util.Xml.newPullParser()
        p.setInput(xml.inputStream(), "UTF-8")
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.eventType != XmlPullParser.START_TAG) continue
            val name = p.getAttributeValue(null, "name") ?: continue
            val value = p.getAttributeValue(null, "value")
            when (p.name) {
                "string" -> ed.putString(name, p.nextText())
                "int" -> value?.toIntOrNull()?.let { ed.putInt(name, it) }
                "long" -> value?.toLongOrNull()?.let { ed.putLong(name, it) }
                "float" -> value?.toFloatOrNull()?.let { ed.putFloat(name, it) }
                "boolean" -> value?.let { ed.putBoolean(name, it.toBoolean()) }
            }
        }
        ed.commit()
    }

    /** Relaunch so every component reloads the restored data. */
    fun restart(ctx: Context) {
        val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        ctx.startActivity(i)
        Runtime.getRuntime().exit(0)
    }
}
