package com.example

import com.example.data.AutoBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBackupRulesTest {
    @Test fun dataFilesAreSaved_runtimeAndTempFilesAreNot() {
        assertTrue(AutoBackup.shouldBackupFile("core_governor_config.json"))
        assertTrue(AutoBackup.shouldBackupFile("battery_history.csv"))
        assertTrue(AutoBackup.shouldBackupFile("battery_model.json.bak"))
        assertTrue(AutoBackup.shouldBackupFile("appearance_background.jpg"))
        assertFalse(AutoBackup.shouldBackupFile("core_governor_config.json.tmp"))
        assertFalse(AutoBackup.shouldBackupFile("cgbinder"))
        assertFalse(AutoBackup.shouldBackupFile("protect_watchdog.sh"))
        assertFalse(AutoBackup.shouldBackupFile("refresh_original.json"))
        assertFalse(AutoBackup.shouldBackupFile(".hidden.json"))
    }

    @Test fun defaultIntervalIsTwelveHoursAndIsOffered() {
        assertEquals(12, AutoBackup.DEFAULT_INTERVAL_HOURS)
        assertTrue(12 in AutoBackup.INTERVAL_CHOICES_HOURS.toList())
        assertEquals(12, AutoBackup.INTERVAL_CHOICES_HOURS[AutoBackup.nearestChoiceIndex(12)])
        assertEquals(24, AutoBackup.INTERVAL_CHOICES_HOURS[AutoBackup.nearestChoiceIndex(20)])
        assertEquals(1, AutoBackup.clampIntervalHours(0))
        assertEquals(168, AutoBackup.clampIntervalHours(1000))
    }

    @Test fun nextDelayIsBoundedByOneIntervalAndAtLeastAMinute() {
        val h = 3_600_000L
        val now = 1_000_000_000_000L
        assertEquals(60_000L, AutoBackup.nextDelayMs(0L, now, 12))
        assertEquals(60_000L, AutoBackup.nextDelayMs(now - 20 * h, now, 12))
        assertEquals(5 * h, AutoBackup.nextDelayMs(now - 7 * h, now, 12))
        // a last-run time in the future (clock moved back) never delays more than one interval
        assertEquals(12 * h, AutoBackup.nextDelayMs(now + 100 * h, now, 12))
    }

    @Test fun backupNamesAreRecognisedAndSortable() {
        val n = "CoreGovernor-autosave-20261219-134500.zip"
        assertTrue(AutoBackup.isBackupName(n))
        assertEquals("20261219-134500", AutoBackup.timestampOfName(n))
        assertFalse(AutoBackup.isBackupName("notes.zip"))
        assertNull(AutoBackup.timestampOfName("CoreGovernor-autosave.zip"))
    }
}
