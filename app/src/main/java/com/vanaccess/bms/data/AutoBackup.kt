// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.vanaccess.bms.R
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Backups made by themselves, encrypted with the owner's password ([Vault]), kept in the app or in
 * a folder the owner chose (which outlives the app). The password is not kept: only the key made
 * from it, itself locked by a key of the phone's secure hardware, in a file no backup carries.
 * Everything here reads or writes files: off the main thread.
 */
object AutoBackup {
    private const val KEY = "gtbms-backup"
    private const val MIME = "application/octet-stream"

    private fun p(c: Context) = c.applicationContext.getSharedPreferences("gt_bms_backup", Context.MODE_PRIVATE)
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun un64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    // ── Choices ──────────────────────────────────────────────────────────────

    val DAYS = listOf(1, 7, 30, 0)
    val KEEP = listOf(3, 5, 10, 20, 0)

    fun ready(c: Context) = p(c).contains("key")
    /** Days between backups, 0 = only by hand. */
    fun everyDays(c: Context) = p(c).getInt("every", 7)
    fun setEveryDays(c: Context, v: Int) = p(c).edit().putInt("every", v).apply()
    /** How many are kept, the older ones deleted by themselves; 0 = all. */
    fun keep(c: Context) = p(c).getInt("keep", 5)
    fun setKeep(c: Context, v: Int) = p(c).edit().putInt("keep", v).apply()
    fun lastMs(c: Context) = p(c).getLong("last", 0)
    /** Why the last one failed, null when it did not. */
    fun lastError(c: Context): String? = p(c).getString("error", null)
    fun folder(c: Context): Uri? = p(c).getString("folder", null)?.let { Uri.parse(it) }

    /** "Documents/GT-BMS", as far as the folder says. */
    fun folderName(c: Context): String? = folder(c)?.let { u ->
        runCatching { DocumentsContract.getTreeDocumentId(u).substringAfter(':').ifBlank { null } }.getOrNull() ?: c.getString(R.string.ab_chosen_folder) }

    // ── The key ──────────────────────────────────────────────────────────────

    private fun phoneKey(make: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY, null) as? SecretKey)?.let { return it }
        if (!make) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    /** Backups made before keep the password they were made with. */
    fun setPassword(c: Context, password: String) {
        val k = Vault.key(password)
        val ci = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, phoneKey(true)) }
        val locked = ci.doFinal(k.bytes)
        p(c).edit().putString("key", b64(locked)).putString("nonce", b64(ci.iv)).putString("salt", b64(k.salt)).putInt("rounds", k.rounds)
            .remove("error").commit()
    }

    /** Null when the phone can no longer open it (moved to another phone): the password is asked again. */
    fun key(c: Context): Vault.Key? = runCatching {
        val s = p(c)
        val ci = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, phoneKey(false), GCMParameterSpec(128, un64(s.getString("nonce", null)!!))) }
        Vault.Key(ci.doFinal(un64(s.getString("key", null)!!)), un64(s.getString("salt", null)!!), s.getInt("rounds", Vault.ROUNDS))
    }.getOrNull()

    fun off(c: Context) {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY) }
        p(c).edit().remove("key").remove("nonce").remove("salt").remove("rounds").remove("error").commit()
    }

    // ── The files ────────────────────────────────────────────────────────────

    /** [file] in the app, or [doc] in the chosen folder. */
    class Item(val name: String, val tMs: Long, val size: Long, val file: File? = null, val doc: Uri? = null)

    private fun own(c: Context) = File(c.applicationContext.filesDir, "backups").apply { mkdirs() }

    private fun inApp(c: Context) = (own(c).listFiles() ?: emptyArray()).mapNotNull { f -> BackupRules.time(f.name)?.let { Item(f.name, it, f.length(), file = f) } }

    private fun inFolder(c: Context, tree: Uri): List<Item> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = mutableListOf<Item>()
        val cur = c.contentResolver.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE), null, null, null) ?: error(c.getString(R.string.ab_no_folder))
        cur.use { while (it.moveToNext()) { val name = it.getString(1) ?: continue
            BackupRules.time(name)?.let { t -> out += Item(name, t, if (it.isNull(2)) 0 else it.getLong(2), doc = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0))) } } }
        return out
    }

    /** Every backup of ours in the place in use, newest first. */
    fun list(c: Context): List<Item> = (folder(c)?.let { inFolder(c, it) } ?: inApp(c)).sortedByDescending { it.tMs }

    fun read(c: Context, i: Item): ByteArray = i.file?.readBytes() ?: Backup.read(c, i.doc!!)

    fun delete(c: Context, i: Item): Boolean = i.file?.delete()
        ?: runCatching { DocumentsContract.deleteDocument(c.contentResolver, i.doc!!) }.getOrDefault(false)

    private fun write(c: Context, name: String, data: ByteArray): Item {
        val tree = folder(c)
        if (tree == null) {
            val tmp = File(own(c), "$name.part"); val f = File(own(c), name)
            tmp.writeBytes(data)
            check(tmp.renameTo(f)) { "cannot write" }
            return Item(name, BackupRules.time(name)!!, f.length(), file = f)
        }
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val doc = runCatching { DocumentsContract.createDocument(c.contentResolver, parent, MIME, name) }.getOrNull() ?: error(c.getString(R.string.ab_no_folder))
        try { c.contentResolver.openOutputStream(doc)?.use { it.write(data) } ?: error("cannot write") }
        catch (e: Exception) { runCatching { DocumentsContract.deleteDocument(c.contentResolver, doc) }; throw e }
        return Item(name, BackupRules.time(name)!!, data.size.toLong(), doc = doc)
    }

    /** A folder of the owner's, or null for the app itself. The app's own backups move to it. */
    @Synchronized fun setFolder(c: Context, tree: Uri?) {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val old = folder(c)
        if (tree != null) c.contentResolver.takePersistableUriPermission(tree, flags)
        p(c).edit().apply { if (tree == null) remove("folder") else putString("folder", tree.toString()) }.remove("error").commit()
        if (tree != null) inApp(c).forEach { i -> runCatching { write(c, i.name, i.file!!.readBytes()); i.file.delete() } }
        if (old != null && old != tree) runCatching { c.contentResolver.releasePersistableUriPermission(old, flags) }
    }

    /**
     * One backup now. It is read back and opened before any old one is deleted; a failure is kept
     * to be shown, and nothing is deleted then.
     */
    @Synchronized fun run(c: Context) {
        try {
            val k = key(c) ?: error(c.getString(R.string.ab_password_again))
            val zip = Backup.bytes(c)
            val now = System.currentTimeMillis()
            val item = write(c, BackupRules.name(now), Vault.seal(zip, k))
            if (!Vault.open(read(c, item), k).contentEquals(zip)) { delete(c, item); error("not written whole") }
            p(c).edit().putLong("last", now).remove("error").commit()
            val all = list(c)
            val old = BackupRules.old(all.map { it.name }, keep(c)).toSet()
            all.filter { it.name in old && it.name != item.name }.forEach { delete(c, it) }
        } catch (e: Exception) {
            p(c).edit().putString("error", e.message ?: e.toString()).commit()
            throw e
        }
    }

    /** From the daily job: a failure is told once, not every day. */
    fun ifDue(c: Context) {
        if (!ready(c) || !BackupRules.due(lastMs(c), everyDays(c), System.currentTimeMillis())) return
        val before = lastError(c)
        runCatching { run(c) }.onFailure {
            if (before == null) com.vanaccess.bms.ui.AdviceText.notifyPlain(c, 29, c.getString(R.string.ab_failed_title), c.getString(R.string.ab_failed, lastError(c) ?: ""))
        }
    }
}
