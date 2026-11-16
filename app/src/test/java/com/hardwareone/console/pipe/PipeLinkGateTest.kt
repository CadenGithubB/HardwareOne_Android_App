package com.hardwareone.console.pipe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The console link gate: one value per pipe session, published on "ready" and cleared on every
 * exit. Stage reports for one session can arrive out of order, so a cleared session never
 * publishes again and an older session's clear never removes a newer session's value.
 */
class PipeLinkGateTest {

    @Test
    fun publishAfterClearOfTheSameSessionIsRejected() {
        val g = LinkGate<String>()
        assertTrue(g.publish(5, "a"))
        assertEquals("a", g.clear(5))
        assertFalse(g.publish(5, "a"))
        assertNull(g.current())
    }

    @Test
    fun clearNullClearsAnything() {
        val g = LinkGate<String>()
        assertTrue(g.publish(9, "a"))
        assertEquals("a", g.clear(null))
        assertNull(g.current())
        // The session it cleared stays cleared.
        assertFalse(g.publish(9, "a"))
        // Nothing published: a null clear is a no-op.
        assertNull(g.clear(null))
        assertTrue(g.publish(10, "b"))
        assertEquals(10L to "b", g.current())
    }

    @Test
    fun clearOfAnOlderSessionKeepsTheNewerValue() {
        val g = LinkGate<String>()
        assertTrue(g.publish(7, "b"))
        assertNull(g.clear(5))
        assertNull(g.clear(6))
        assertEquals(7L to "b", g.current())
    }

    @Test
    fun clearOfANewerSessionClearsAnOlderValue() {
        val g = LinkGate<String>()
        assertTrue(g.publish(5, "a"))
        assertEquals("a", g.clear(6))
        assertNull(g.current())
        assertFalse(g.publish(6, "b"))
    }

    @Test
    fun clearReturnsTheClearedValueOnce() {
        val g = LinkGate<String>()
        assertNull(g.clear(3))
        assertTrue(g.publish(4, "x"))
        assertEquals("x", g.clear(4))
        // Idempotent: the second clear finds nothing (the caller's release runs once).
        assertNull(g.clear(4))
        assertNull(g.clear(null))
    }

    @Test
    fun publishOfANewerSessionReplaces() {
        val g = LinkGate<String>()
        assertTrue(g.publish(1, "a"))
        assertTrue(g.publish(2, "b"))
        assertEquals(2L to "b", g.current())
        // A late publish of the older session never overtakes it.
        assertFalse(g.publish(1, "a"))
        assertEquals(2L to "b", g.current())
    }

    @Test
    fun readyAfterEndingForOneSessionIsRejected() {
        val g = LinkGate<String>()
        assertTrue(g.publish(4, "s4"))
        assertEquals("s4", g.clear(4))
        // Session 5: its "ending" overtakes its "ready".
        assertNull(g.clear(5))
        assertFalse(g.publish(5, "s5"))
        assertNull(g.current())
        // The next session publishes as usual.
        assertTrue(g.publish(6, "s6"))
        assertEquals(6L to "s6", g.current())
    }

    @Test
    fun sessionZeroAndBelowNeverPublish() {
        val g = LinkGate<String>()
        assertFalse(g.publish(0, "a"))
        assertFalse(g.publish(-1, "a"))
        assertNull(g.current())
    }
}
