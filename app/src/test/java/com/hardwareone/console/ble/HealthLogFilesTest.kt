package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finding the newest health log under /logging_captures/sensors (System_SensorLogging.cpp). */
class HealthLogFilesTest {

    private fun dir(n: String) = FileEntry(n, isDir = true, sizeLabel = "", count = null, perms = 0)
    private fun file(n: String) = FileEntry(n, isDir = false, sizeLabel = "1 KB", count = null, perms = 0)

    @Test
    fun dayFoldersNewestFirstThenBootFolders() {
        val dirs = HealthLogFiles.dirsNewestFirst(
            listOf(dir("boot-000009"), dir("2026-07-26"), dir("boot-000010"), dir("2026-07-27"), dir("tracks"), file("x.csv")),
        )
        assertEquals(
            listOf("2026-07-27", "2026-07-26", "boot-000010", "boot-000009").map { "${HealthLogFiles.ROOT}/$it" },
            dirs,
        )
    }

    @Test
    fun newestHealthFileByStamp() {
        assertEquals(
            "health-boot10-500.csv",
            HealthLogFiles.newest(listOf(file("health-boot9-90000.csv"), file("health-boot10-500.csv"), file("sensors-x.txt"))),
        )
        assertEquals("health-2026-07-27.csv", HealthLogFiles.newest(listOf(file("health-2026-07-27.csv"))))
        assertNull(HealthLogFiles.newest(listOf(file("sensors-2026-07-27T14-30-00.txt"), dir("health-dir.csv"))))
    }

    @Test
    fun sealedHeader() {
        assertTrue(HealthLogFiles.isSealed("#HW1ENC v1\nAAAA"))
        assertFalse(HealthLogFiles.isSealed("time,r1_hr\n"))
    }
}
