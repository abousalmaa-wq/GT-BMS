// SPDX-License-Identifier: GPL-3.0-or-later
package com.vanaccess.bms.data

import org.junit.Assert.*
import org.junit.Test

class VaultTest {
    private val data = ByteArray(50_000) { (it * 7).toByte() }

    @Test fun opensOnlyWithItsPassword() {
        val k = Vault.key("secret1", rounds = 1000)
        val f = Vault.seal(data, k)
        assertTrue(Vault.isVault(f)); assertFalse(Vault.isVault(data))
        assertArrayEquals(data, Vault.open(f, "secret1"))
        assertTrue(Vault.fits(f, k)); assertArrayEquals(data, Vault.open(f, k))
        assertFalse(Vault.fits(f, Vault.key("secret1", rounds = 1000)))
        assertThrows(Vault.WrongPassword::class.java) { Vault.open(f, "secret2") }
        assertFalse(f.contentEquals(Vault.seal(data, k)))                    // never the same nonce
    }

    @Test fun aChangedFileDoesNotOpen() {
        val f = Vault.seal(data, Vault.key("secret1", rounds = 1000))
        for (i in listOf(15, 30, 60, f.size - 1)) {
            val g = f.copyOf(); g[i] = (g[i] + 1).toByte()
            assertThrows(Vault.WrongPassword::class.java) { Vault.open(g, "secret1") }
        }
        assertThrows(IllegalArgumentException::class.java) { Vault.open(data, "secret1") }
    }

    @Test fun oldBackupsGoAndOthersStay() {
        val day = 86_400_000L; val t0 = 1_790_000_000_000L
        val names = (0..6).map { BackupRules.name(t0 + it * day) }
        assertEquals(setOf(names[0], names[1]), BackupRules.old(names.shuffled() + "holiday.zip" + "GT-BMS-backup-20260101.zip", 5).toSet())
        assertTrue(BackupRules.old(names, 0).isEmpty()); assertTrue(BackupRules.old(names, 7).isEmpty())
        assertNull(BackupRules.time("GT-BMS-auto-x.gtbms"))
        assertEquals(t0 / 1000, BackupRules.time(names[0])!! / 1000)
    }

    @Test fun due() {
        val day = 86_400_000L; val now = 100 * day
        assertFalse(BackupRules.due(0, 0, now)); assertTrue(BackupRules.due(0, 1, now))
        assertFalse(BackupRules.due(now - day / 2, 1, now)); assertTrue(BackupRules.due(now - day, 1, now))
        assertFalse(BackupRules.due(now - 3 * day, 7, now)); assertTrue(BackupRules.due(now + 5 * day, 7, now))
    }
}
