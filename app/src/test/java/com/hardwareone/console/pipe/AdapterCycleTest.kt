package com.hardwareone.console.pipe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When Bluetooth reports STATE_ON, the server open then is dropped only if its OFF never reached
 * the runtime (a stack restart): after a seen OFF the tick's fresh server is kept (2026-10-20 joint
 * run, H6: server#2 opened by the tick was closed again 0.2 s later by STATE_ON).
 */
class AdapterCycleTest {
    @Test
    fun anOnWithoutASeenOffResetsTheServer() {
        assertTrue(AdapterCycle().onNeedsReset())
    }

    @Test
    fun anOnAfterASeenOffKeepsTheFreshServer() {
        val cycle = AdapterCycle()
        cycle.off()
        assertFalse(cycle.onNeedsReset())
    }

    @Test
    fun turningOffThenOffIsOneCycle() {
        val cycle = AdapterCycle()
        cycle.off() // TURNING_OFF
        cycle.off() // OFF
        assertFalse(cycle.onNeedsReset())
    }

    @Test
    fun eachOnStartsANewCycle() {
        val cycle = AdapterCycle()
        cycle.off()
        assertFalse(cycle.onNeedsReset())
        // A second ON with no OFF in between: the stack restarted unseen, so the server is stale.
        assertTrue(cycle.onNeedsReset())
    }
}
