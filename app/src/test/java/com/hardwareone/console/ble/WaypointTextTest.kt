package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `waypoint list` (System_Maps.cpp cmd_waypoint); over BLE the executor stamps the reply `OK: `. */
class WaypointTextTest {

    @Test
    fun headerWithAndWithoutStamp() {
        assertEquals(3, WaypointText.parseHeader("OK: Waypoints (3/16):"))
        assertEquals(0, WaypointText.parseHeader("Waypoints (0/16):"))
        assertNull(WaypointText.parseHeader("Error: Debug buffer unavailable"))
    }

    @Test
    fun rows() {
        val w = WaypointText.parseRow("  4*: Home (40.61234, -74.10456)")!!
        assertEquals(4, w.index)
        assertTrue(w.isTarget)
        assertEquals("Home", w.name)
        assertEquals(-74.10456, w.lon, 1e-9)
    }
}
