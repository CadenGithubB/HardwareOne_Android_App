package com.hardwareone.console.pipe

import com.hardwareone.console.pipe.PipeSession.Rx
import com.hardwareone.console.pipe.PipeSession.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The version-mismatch rules of firmware-009 §5.4 on the phone, without threads: which session
 * failures set [PipeSession.versionMismatch] (and so make [PipeSession.failureFrame] the version
 * signal), and the 3-strike [PipeVersionLatch] with what does and does not reset it.
 */
class PipeVersionLatchTest {

    private fun end(
        kind: PipeEndKind = PipeEndKind.PROTOCOL,
        error: PipeError? = PipeError.UNSUPPORTED_VERSION,
        ready: Boolean = false,
        mismatch: Boolean = true,
    ) = PipeEnd(1, kind, error, unsettled = false, authenticated = true, ready = ready, versionMismatch = mismatch)

    // ---- PipeSession ---------------------------------------------------------------------------

    /**
     * In AWAIT_HELLO, any header version other than 2 fails UNSUPPORTED_VERSION with
     * versionMismatch; the failure frame is exactly the v1-header signal (firmware-009 §6.2 #8),
     * never built from our own version byte.
     */
    @Test
    fun anotherVersionInHelloStateSetsVersionMismatchAndTheSignalIsTheFailureFrame() {
        for (version in listOf(1, 3, 0, 0xff)) {
            val rig = PipeRig(maxFrame = 219)
            val hello = rawFrame(Op.HELLO, 0, 0, F_BOTH, helloBody(219, maxStreams = 3, reserved = 1), version = version)
            assertEquals("version $version", Rx.REJECTED, deliver(rig.session, hello))
            assertEquals(State.FAILED, rig.session.state)
            assertEquals(PipeError.UNSUPPORTED_VERSION, rig.session.error)
            assertTrue("version $version", rig.session.versionMismatch)
            assertFalse(rig.session.helloAckSent)
            val out = ByteArray(512)
            val n = rig.session.failureFrame(out)
            assertEquals("version $version", "0125000000000000020003000200", toHex(out.copyOf(n)))
            assertEquals("version $version", toHex(PipeWire.VERSION_SIGNAL), toHex(out.copyOf(n)))
            assertEquals("header byte 0 is v1's, not ours", 1, out[0].toInt())
        }
    }

    /** Our own version with a bad HELLO, or another version after READY, is no version mismatch. */
    @Test
    fun otherFailuresLeaveVersionMismatchFalse() {
        val bad = PipeRig(maxFrame = 219)
        // Our v2 header with a v1 HELLO body (two streams): a bad HELLO, not a version mismatch.
        assertEquals(Rx.REJECTED, deliver(bad.session, rawFrame(Op.HELLO, 0, 0, F_BOTH, helloBody(219, maxStreams = 2))))
        assertEquals(PipeError.BAD_PROTOCOL, bad.session.error)
        assertFalse(bad.session.versionMismatch)

        val ready = PipeRig(maxFrame = 219)
        ready.hello()
        val ping = rawFrame(Op.PING, 0, ready.device.seq, F_BOTH, le32(1), version = 1)
        assertEquals(Rx.REJECTED, deliver(ready.session, ping))
        assertEquals(PipeError.UNSUPPORTED_VERSION, ready.session.error)
        assertFalse("after READY: an ordinary failure", ready.session.versionMismatch)

        val silent = PipeRig(start = 0, maxFrame = 219)
        assertFalse(silent.session.tick(PipeWire.HELLO_DEADLINE_MS))
        assertEquals(PipeError.DEADLINE, silent.session.error)
        assertFalse(silent.session.versionMismatch)
    }

    // ---- PipeVersionLatch ----------------------------------------------------------------------

    @Test
    fun threeMismatchEndsInARowLatchOnTheThird() {
        val latch = PipeVersionLatch()
        assertEquals(3, PipeVersionLatch.LIMIT)
        assertFalse(latch.onEnd(end()))
        assertFalse(latch.onEnd(end()))
        assertFalse(latch.latched)
        assertTrue("the third latches", latch.onEnd(end()))
        assertTrue(latch.latched)
        assertFalse("a fourth reports nothing new", latch.onEnd(end()))
        assertTrue(latch.latched)
        assertEquals(3, latch.strikes)
    }

    @Test
    fun aReadySessionResetsTheStreak() {
        val latch = PipeVersionLatch()
        latch.onEnd(end())
        latch.onEnd(end())
        assertFalse(latch.onEnd(end(kind = PipeEndKind.TRANSPORT, error = PipeError.CANCELLED, ready = true, mismatch = false)))
        assertEquals(0, latch.strikes)
        latch.onEnd(end())
        latch.onEnd(end())
        latch.onReady()
        assertEquals("READY reported by the stage resets it too", 0, latch.strikes)
        latch.onEnd(end())
        latch.onEnd(end())
        assertTrue(latch.onEnd(end()))
        // A READY session after the latch (e.g. after Retry) unlatches.
        latch.onEnd(end(kind = PipeEndKind.CANCELLED, error = PipeError.CANCELLED, ready = true, mismatch = false))
        assertFalse(latch.latched)
    }

    /** Authentication, transport and pre-READY protocol ends neither add to the streak nor reset it, as on the P4. */
    @Test
    fun otherEndsNeitherAddNorReset() {
        val latch = PipeVersionLatch()
        latch.onEnd(end())
        latch.onEnd(end(kind = PipeEndKind.AUTH, error = PipeError.NOT_AUTHORIZED, mismatch = false))
        latch.onEnd(end(kind = PipeEndKind.TRANSPORT, error = PipeError.DEADLINE, mismatch = false))
        latch.onEnd(end(kind = PipeEndKind.PROTOCOL, error = PipeError.BAD_PROTOCOL, mismatch = false))
        assertEquals(1, latch.strikes)
        latch.onEnd(end())
        assertTrue(latch.onEnd(end()))
    }

    /** Retry, Stop/Start and Forget clear it (the owner calls clear()). */
    @Test
    fun clearUnlatches() {
        val latch = PipeVersionLatch()
        repeat(3) { latch.onEnd(end()) }
        assertTrue(latch.latched)
        latch.clear()
        assertFalse(latch.latched)
        assertEquals(0, latch.strikes)
        assertFalse(latch.onEnd(end()))
        assertEquals(1, latch.strikes)
    }
}
