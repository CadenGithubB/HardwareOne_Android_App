package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `status json` (System_Utils.cpp buildSystemInfoJson) as firmware 1.0 sends it. */
class DeviceStatusTest {

    @Test
    fun missingStorageFiguresAreUnavailableNotZero() {
        val s = DeviceStatus.parse("""{"schema":1,"fw":"1.0","storage":{}}""")!!
        assertFalse(s.storage!!.available)
        assertNull(s.storage!!.totalKb)
        val ok = DeviceStatus.parse("""{"schema":1,"storage":{"total_kb":1024,"used_kb":0,"free_kb":1024}}""")!!
        assertTrue(ok.storage!!.available)
        assertEquals(0, ok.storage!!.usedKb)
    }

    @Test
    fun errorObjectIsNotAStatus() {
        assertNull(DeviceStatus.parse("""{"error":"oom"}"""))
    }
}
