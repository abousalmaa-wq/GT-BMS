// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.data

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * An encrypted backup: AES-256-GCM with a key made from a password (PBKDF2-HMAC-SHA256). Anything
 * changed in the file, or another password, and it does not open. The phone writes it, the phone
 * and the computer read it.
 *
 * "GTBMSENC" · version 1 · rounds (int) · salt 16 · nonce 12 · encrypted data (with its 16-byte tag)
 */
object Vault {
    const val EXT = "gtbms"
    const val MIN_PASSWORD = 6
    const val ROUNDS = 210_000
    private val MAGIC = "GTBMSENC".toByteArray()
    private const val HEAD = 8 + 1 + 4 + 16 + 12
    private const val MAX_ROUNDS = 5_000_000

    class WrongPassword : Exception("wrong password, or a damaged file")

    /** The key and what it was made with; the password itself is never kept. */
    class Key(val bytes: ByteArray, val salt: ByteArray, val rounds: Int)

    fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

    /** Slow on purpose: off the main thread. */
    fun key(password: String, salt: ByteArray = random(16), rounds: Int = ROUNDS): Key {
        val spec = PBEKeySpec(password.toCharArray(), salt, rounds, 256)
        return try { Key(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, salt, rounds) } finally { spec.clearPassword() }
    }

    fun isVault(b: ByteArray) = b.size > HEAD && MAGIC.indices.all { b[it] == MAGIC[it] }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, head: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(head)
    }

    fun seal(data: ByteArray, k: Key): ByteArray {
        val nonce = random(12)
        val out = ByteArrayOutputStream(data.size + HEAD + 16)
        DataOutputStream(out).apply { write(MAGIC); writeByte(1); writeInt(k.rounds); write(k.salt); write(nonce) }
        val head = out.toByteArray()
        out.write(cipher(Cipher.ENCRYPT_MODE, k.bytes, nonce, head).doFinal(data))
        return out.toByteArray()
    }

    private class Head(val rounds: Int, val salt: ByteArray, val nonce: ByteArray)
    private fun head(b: ByteArray): Head {
        require(isVault(b)) { "not an encrypted GT-BMS backup" }
        val d = DataInputStream(b.inputStream(8, HEAD - 8))
        require(d.readByte().toInt() == 1) { "made by a newer GT-BMS" }
        val rounds = d.readInt()
        require(rounds in 1..MAX_ROUNDS) { "damaged file" }
        return Head(rounds, ByteArray(16).also { d.readFully(it) }, ByteArray(12).also { d.readFully(it) })
    }

    /** True when [k] is the key this file was made with. */
    fun fits(b: ByteArray, k: Key) = head(b).let { it.rounds == k.rounds && it.salt.contentEquals(k.salt) }

    fun open(b: ByteArray, k: Key): ByteArray {
        val h = head(b)
        return try { cipher(Cipher.DECRYPT_MODE, k.bytes, h.nonce, b.copyOf(HEAD)).doFinal(b, HEAD, b.size - HEAD) }
        catch (e: GeneralSecurityException) { throw WrongPassword() }
    }

    fun open(b: ByteArray, password: String): ByteArray = head(b).let { open(b, key(password, it.salt, it.rounds)) }
}

/** When a backup is due, and which old ones go. */
object BackupRules {
    private val NAME = Regex("GT-BMS-auto-(\\d{8}-\\d{6})\\.gtbms")
    private fun fmt() = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)

    fun name(now: Long) = "GT-BMS-auto-${fmt().format(java.util.Date(now))}.${Vault.EXT}"

    /** When a backup of ours was made, from its name; null = another file, never touched. */
    fun time(name: String): Long? = NAME.matchEntire(name)?.let { m -> runCatching { fmt().parse(m.groupValues[1])?.time }.getOrNull() }

    /** [everyDays] 0 = off. A clock set back does not stop the backups. */
    fun due(lastMs: Long, everyDays: Int, now: Long) = everyDays > 0 && (now < lastMs || now - lastMs >= everyDays * 86_400_000L - 3 * 3_600_000L)

    /** The ones to delete so that the newest [keep] stay (0 = keep all). Only names of ours. */
    fun old(names: List<String>, keep: Int): List<String> =
        if (keep <= 0) emptyList() else names.filter { time(it) != null }.sortedByDescending { time(it) }.drop(keep)
}
