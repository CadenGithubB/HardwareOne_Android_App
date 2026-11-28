package com.hardwareone.console.ui

import com.hardwareone.console.pipe.PipeError
import com.hardwareone.console.pipe.PipeStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhonePipeDiagnosticsTest {
    @Test
    fun theLastEndIsNamedAsTheFirmwareNamesIt() {
        assertNull(lastErrorText(PipeStats()))
        assertEquals("must-understand (19)", lastErrorText(PipeStats(lastError = PipeError.MUST_UNDERSTAND, lastErrorCode = 19)))
        // An unknown code keeps the raw number the P4 sent, not OTHER's 0.
        assertEquals("other (42)", lastErrorText(PipeStats(lastError = PipeError.OTHER, lastErrorCode = 42)))
        assertEquals("protocol (1)", lastErrorText(PipeStats(lastError = PipeError.BAD_PROTOCOL)))
        assertEquals("version (2)", lastErrorText(PipeStats(lastError = PipeError.UNSUPPORTED_VERSION)))
    }

    @Test
    fun aChannelVersionEndNamesBothVersionsNeverTheSecret() {
        assertEquals(
            "Phone link channel version mismatch (HardwareOne speaks 2, this app 1): update the app or the firmware",
            channelVersionText(PipeStats(deviceChannelVersion = 2)),
        )
        assertEquals(
            "Phone link channel version mismatch (this app 1): update the app or the firmware",
            channelVersionText(PipeStats()),
        )
    }

    @Test
    fun theCapabilityWordNamesItsKnownBits() {
        assertEquals("0x3 (relay, console)", capsText(3))
        assertEquals("0x1 (relay)", capsText(1))
        assertEquals("0x0", capsText(0))
        assertEquals("0x80000102 (console)", capsText(0x80000102))
    }
}
