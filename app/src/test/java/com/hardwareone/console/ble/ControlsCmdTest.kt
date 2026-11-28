package com.hardwareone.console.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `controls json <module>` rows carry `key` (the JSON name) and `cmd` (the set command). Only
 * `cmd` may be sent; a row without one is not settable (System_Settings.cpp).
 */
class ControlsCmdTest {

    private val module = ControlsModule.parse(
        """{"schema":1,"module":"debug","name":"Debug","entries":[
            {"key":"capture","cmd":"debugcapture","label":"Capture debug","type":"bool","value":false},
            {"key":"crashCount","label":"Crashes","type":"int","value":3},
            {"key":"tofPollingMs","cmd":"tofpollingms","label":"Poll","type":"int","value":100,"min":50,"max":1000},
            {"key":"gain","cmd":"   ","label":"Gain","type":"float","value":0.25,"readOnly":false}
        ]}""",
    )!!

    @Test
    fun cmdIsParsedSeparatelyFromKey() {
        val e = module.entries[0]
        assertEquals("capture", e.key)
        assertEquals("debugcapture", e.cmd)
        assertFalse(e.readOnly)
        assertEquals("tofpollingms", module.entries[2].cmd)
    }

    @Test
    fun rowWithoutCmdIsReadOnly() {
        val e = module.entries[1]
        assertNull(e.cmd)
        assertTrue(e.readOnly)
        // A blank cmd is no command either.
        assertNull(module.entries[3].cmd)
        assertTrue(module.entries[3].readOnly)
    }

    @Test
    fun floatDisplayUsesADecimalPoint() {
        val prev = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val m = ControlsModule.parse(
                """{"module":"m","entries":[{"key":"g","cmd":"g","type":"float","value":0.25}]}""",
            )!!
            assertEquals("0.25", m.entries.single().displayValue)
        } finally {
            java.util.Locale.setDefault(prev)
        }
    }
}
