package com.hardwareone.console.pipe

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * The phone link decoupled from relay forwarding (P1, A1) at engine level, inner protocol v2, on
 * the engine's real threads with the [SecureRig] fakes:
 *
 *  - relay forwarding off, or no destination stored ([PipeGate.relayAvailable] false): the session
 *    still reaches READY and stays up, every relay OPEN gets OPEN_ERR 16 (SERVICE_OFF) before the
 *    allowlist, the VPN check or any connect, and switching relay off mid-session
 *    ([PipeEngine.relayOff]) ends live streams with code 16 without ending the session; the flag
 *    change goes out as LINK_STATE (RELAY_ON cleared);
 *  - the version signal (firmware-009 §5.4, §6.2 #8): an inner HELLO under any inner version other
 *    than 2 is answered, as the phone's first and only inner frame and before any HELLO_ACK, with
 *    exactly `01 25 0000 00000000 0200 03 00 | 0200` (a stream-0 RESET 2 under the v1 header byte),
 *    and the session ends UNSUPPORTED_VERSION with [PipeEnd.versionMismatch];
 *  - the 3-strike [PipeVersionLatch] fed with the ends the engine reports.
 *
 * The expected signal bytes are written out from firmware-009 §5.4 and match X2 v2's
 * `version_reset_v1_header` vector, never the phone's own encoder.
 */
class PipeEngineLinkTest {
    private val rigs = CopyOnWriteArrayList<SecureRig>()

    @After
    fun closeRigs() {
        rigs.forEach { it.close() }
    }

    private fun rig() = SecureRig().also { rigs += it }

    /** Waits for the session's end, lets the teardown finish, and checks it is [expected], once. */
    private fun assertEndedOnce(r: SecureRig, expected: PipeEnd, disconnects: Int = 1): EndRecord {
        val end = r.awaitEnd(timeoutMs = 7_000)
        Thread.sleep(150)
        r.sync()
        assertEquals(expected, end.end)
        assertEquals("PipeEnd once per session", 1, r.endsOf().size)
        assertFalse("the engine is idle when PipeEnd arrives", end.activeAtEnd)
        assertEquals("disconnects", disconnects, r.link.disconnects.size)
        return end
    }

    /** A v2 P4's inner HELLO body (firmware-009 §5.1): nonce8 ‖ 3 streams ‖ p4Flags (console offered) ‖ offer. */
    private fun v2HelloBody(offer: Int) = helloBody(offer, maxStreams = 3, reserved = 1)

    /** A v1 P4's inner HELLO body: nonce8 ‖ 2 streams ‖ 0 ‖ offer. */
    private fun v1HelloBody(offer: Int) = helloBody(offer, maxStreams = 2, reserved = 0)

    /**
     * Begin, subscribe, handshake, then the P4's inner HELLO under header version [version] at
     * sequence 0 (a v1 P4's HELLO for version 1, the v2 body for any other).
     */
    private fun mismatchedHello(r: SecureRig, version: Int) {
        Poll.until("engine idle") { !r.engine.active }
        assertTrue(r.begin())
        r.subscribe()
        r.awaitStage("secure")
        // The CONFIRM's completion has arrived: nothing of ours is outstanding when the HELLO lands.
        r.awaitQuiet()
        val body = if (version == 1) v1HelloBody(r.p4.inner.value) else v2HelloBody(r.p4.inner.value)
        r.sendFrame(rawFrame(Op.HELLO, 0, 0, F_BOTH, body, version = version))
    }

    private fun pongFor(r: SecureRig, cookie: Long) = r.await("PONG $cookie") { it.op == Op.PONG && u32(it.body, 0) == cookie }

    // ---- Relay forwarding off / no destination ----------------------------------------------------

    /**
     * Relay off (or no destination): the link still reaches READY (HELLO_ACK without RELAY_ON), an
     * OPEN gets OPEN_ERR 16 before the allowlist, the VPN check or any connect, the session answers
     * PINGs and stays READY, and switching relay on admits again on the same session.
     */
    @Test
    fun relayOffRefusesOpensWithCode16BeforeTheAllowlistAndKeepsTheSession() {
        val r = rig()
        r.gate.relay = false
        r.ready()
        assertEquals("ready", r.engine.currentStats.stage)
        assertEquals("HELLO_ACK flags: no RELAY_ON", 0, r.sync().first { it.op == Op.HELLO_ACK }.body[17].toInt())

        r.open(1, 443)
        assertArrayEquals(le16(PipeError.SERVICE_OFF.code), r.await("OPEN_ERR 1") { it.op == Op.OPEN_ERR && it.id == 1 }.body)
        r.open(2, 8443)
        assertArrayEquals(le16(16), r.await("OPEN_ERR 2") { it.op == Op.OPEN_ERR && it.id == 2 }.body)
        assertTrue("the allowlist is never consulted while relay is off", r.gate.seen.isEmpty())
        assertEquals("nor the VPN", 0, r.gate.vpnChecks.get())
        assertEquals("no connect", 0, r.connector.calls.size)

        r.send(Op.PING, 0, le32(0x0badf00dL))
        pongFor(r, 0x0badf00dL)
        assertEquals("ready", r.engine.currentStats.stage)

        r.gate.relay = true
        r.engine.flagsChanged()
        val socket = r.openStream(3, 443)
        r.data(3, byteArrayOf(1, 2, 3))
        Poll.until("stream 3 to TCP") { socket.writtenBytes.size == 3 }
        r.awaitQuiet()
        assertEquals(mapOf(PipeError.SERVICE_OFF to 2), r.engine.currentStats.refused)
        assertTrue("the session never ended", r.ends.isEmpty())
        assertTrue(r.link.disconnects.isEmpty())
        r.assertWellFormed(487)
    }

    /**
     * Relay switched off mid-session: in one engine step the gate turns false and every live relay
     * stream ends with code 16 (RESET once open, OPEN_ERR while connecting), its sockets close, a
     * late connect result is dropped, later OPENs get OPEN_ERR 16 with no connect, and the session,
     * its IDs and sequences carry on; switching relay on admits again.
     */
    @Test
    fun relayOffMidSessionEndsLiveStreamsWithCode16AndKeepsTheSession() {
        val r = rig()
        r.ready()
        val s1 = r.openStream(1, 443)
        val hold = CountDownLatch(1)
        val late = r.connector.plan(8443, ConnectPlan(hold = hold))
        r.open(2, 8443)
        Poll.until("connect 2 started") { r.connector.callsTo(8443) == 1 }

        r.engine.relayOff { r.gate.relay = false }
        assertArrayEquals(le16(16), r.await("RESET 1") { it.op == Op.RESET && it.id == 1 }.body)
        assertArrayEquals(le16(16), r.await("OPEN_ERR 2") { it.op == Op.OPEN_ERR && it.id == 2 }.body)
        Poll.until("socket 1 closed") { s1.closed }
        hold.countDown()
        Poll.until("late socket closed") { late.returned && late.socket.closed }

        r.open(3, 9443)
        assertArrayEquals(le16(16), r.await("OPEN_ERR 3") { it.op == Op.OPEN_ERR && it.id == 3 }.body)
        assertEquals(0, r.connector.callsTo(9443))
        r.send(Op.PING, 0, le32(77))
        pongFor(r, 77)
        assertEquals("ready", r.engine.currentStats.stage)
        assertTrue("the flag change went out", r.sync().any { it.op == Op.LINK_STATE && u32(it.body, 0) == 0L })

        r.gate.relay = true
        r.engine.flagsChanged()
        r.openStream(4, 9444)
        r.awaitQuiet()
        assertTrue("no OPEN_OK for the cancelled connect", r.sync().none { it.id == 2 && it.op == Op.OPEN_OK })
        assertEquals(mapOf(PipeError.SERVICE_OFF to 2), r.engine.currentStats.refused)
        assertEquals(mapOf(PipeError.SERVICE_OFF to 1), r.engine.currentStats.resets)
        assertTrue("the session never ended", r.ends.isEmpty())
        assertTrue(r.link.disconnects.isEmpty())
        r.assertWellFormed(487)
    }

    /**
     * Relay off announces RELAY_ON 0 ahead of the RESETs it causes, even inside the 1 s LINK_STATE
     * spacing (firmware-010 §2), so the P4 stops choosing the phone path before the streams end.
     */
    @Test
    fun relayOffAnnouncesRelayOnZeroAheadOfItsResetsEvenInsideTheSpacing() {
        val r = rig()
        r.ready()
        r.openStream(1, 443)
        r.awaitQuiet()
        // A LINK_STATE goes out just before (CONSOLE_WANTED rises), so the next one falls inside the spacing.
        r.gate.console = true
        r.engine.flagsChanged()
        r.await("LINK_STATE 3") { it.op == Op.LINK_STATE && u32(it.body, 0) == 3L }
        r.engine.relayOff { r.gate.relay = false }
        val reset = r.await("RESET 1") { it.op == Op.RESET && it.id == 1 }
        assertArrayEquals(le16(16), reset.body)
        val off = r.await("LINK_STATE 2") { it.op == Op.LINK_STATE && u32(it.body, 0) == 2L }
        assertTrue("RELAY_ON 0 announced ahead of the RESET", off.sent.index < reset.sent.index)
        assertEquals("ready", r.engine.currentStats.stage)
        assertTrue("the session never ended", r.ends.isEmpty())
    }

    /**
     * relayOff with nothing live ends nothing and keeps the session: the only value is the
     * LINK_STATE with RELAY_ON cleared (firmware-009 §5.1); a later OPEN is refused with 16.
     */
    @Test
    fun relayOffWithNoStreamsSendsOnlyTheLinkState() {
        val r = rig()
        r.ready()
        r.awaitQuiet()
        val before = r.link.sent.size
        r.engine.relayOff { r.gate.relay = false }
        Thread.sleep(150)
        assertEquals("nothing to end: one LINK_STATE", before + 1, r.link.sent.size)
        val ls = r.sync().last()
        assertEquals(toHex(rawFrame(Op.LINK_STATE, 0, 1, F_BOTH, le32(0))), toHex(ls.bytes))
        r.open(1, 443)
        assertArrayEquals(le16(16), r.await("OPEN_ERR 1") { it.op == Op.OPEN_ERR && it.id == 1 }.body)
        assertTrue(r.ends.isEmpty())
    }

    // ---- The version signal (firmware-009 §5.4) ----------------------------------------------------

    /**
     * A v1 P4's inner HELLO (header byte 0 = 1, two streams): the phone's first and only inner frame
     * is exactly `01 25 0000 00000000 0200 03 00 | 0200` (14 B, stream-0 RESET 2 under the v1 header
     * byte at sequence 0, outer counter 1), sent before any HELLO_ACK; then the session ends
     * PROTOCOL / UNSUPPORTED_VERSION, authenticated, not ready, with versionMismatch, and the link is
     * dropped. No cooldown kind: not AUTH (X2 v2 `p4_hello_v1`).
     */
    @Test
    fun aV1InnerHelloIsAnsweredWithTheVersionSignalAsTheFirstInnerFrame() {
        val r = rig()
        mismatchedHello(r, version = 1)
        assertEndedOnce(
            r,
            PipeEnd(r.token, PipeEndKind.PROTOCOL, PipeError.UNSUPPORTED_VERSION, unsettled = false, authenticated = true, ready = false, versionMismatch = true),
        )
        val frames = r.sync()
        assertEquals("exactly one inner frame: HELLO, CONFIRM, then the signal", 3, r.link.sent.size)
        val signal = frames.single()
        assertEquals("0125000000000000020003000200", toHex(signal.bytes))
        assertEquals(norm("01 25 0000 00000000 0200 03 00 | 0200"), toHex(signal.bytes))
        assertEquals("the v1 header byte, not ours", 1, signal.frame.version)
        assertEquals(toHex(PipeWire.VERSION_SIGNAL), toHex(signal.bytes))
        assertEquals(14, signal.bytes.size)
        assertEquals("the first secure DATA value", 1L, signal.counter)
        assertTrue("no HELLO_ACK", frames.none { it.op == Op.HELLO_ACK })
        assertEquals(emptyList<Int>(), r.conn.p4Errors.toList())
        assertEquals("handshake", r.stages.first { it.first == r.token }.second)
        assertTrue("never ready", r.stages.none { it.first == r.token && it.second == "ready" })
    }

    /** Generic over the inner version: any version byte other than 2 gets the same v1-header signal. */
    @Test
    fun anyOtherInnerHelloVersionGetsTheSameSignal() {
        for (version in listOf(3, 0, 0xff)) {
            val r = rig()
            mismatchedHello(r, version = version)
            val end = assertEndedOnce(
                r,
                PipeEnd(r.token, PipeEndKind.PROTOCOL, PipeError.UNSUPPORTED_VERSION, unsettled = false, authenticated = true, ready = false, versionMismatch = true),
            )
            assertTrue("version $version", end.end.versionMismatch)
            assertEquals("version $version", "0125000000000000020003000200", toHex(r.sync().single().bytes))
        }
    }

    /**
     * After READY a version error is an ordinary inner failure: the usual best-effort RESET 2 at the
     * next sequence (HELLO_ACK took 0), no versionMismatch, no strike.
     */
    @Test
    fun aVersionErrorAfterReadyIsAnOrdinaryFailureAndNoStrike() {
        val r = rig()
        r.ready()
        r.awaitQuiet()
        r.sendFrame(rawFrame(Op.PING, 0, r.p4.inner.seq++, F_BOTH, le32(9), version = 1))
        assertEndedOnce(r, PipeEnd(r.token, PipeEndKind.PROTOCOL, PipeError.UNSUPPORTED_VERSION, unsettled = false, authenticated = true, ready = true))
        val reset = r.sync().last()
        assertEquals(norm("02 25 0000 01000000 0200 03 00 | 0200"), toHex(reset.bytes))
        val latch = PipeVersionLatch()
        assertFalse(latch.onEnd(r.ends.single().end))
        assertEquals(0, latch.strikes)
    }

    /** A malformed inner HELLO under our own v2 header (two streams) still gets nothing before HELLO_ACK (only a version mismatch does). */
    @Test
    fun aBadV2InnerHelloStillSendsNothing() {
        val r = rig()
        Poll.until("engine idle") { !r.engine.active }
        assertTrue(r.begin())
        r.subscribe()
        r.awaitStage("secure")
        r.awaitQuiet()
        r.sendFrame(rawFrame(Op.HELLO, 0, 0, F_BOTH, v1HelloBody(r.p4.inner.value), version = PipeWire.VERSION))
        assertEndedOnce(r, PipeEnd(r.token, PipeEndKind.PROTOCOL, PipeError.BAD_PROTOCOL, unsettled = false, authenticated = true, ready = false))
        assertEquals("HELLO and CONFIRM only", 2, r.link.sent.size)
    }

    // ---- The 3-strike latch, fed by the engine ------------------------------------------------------

    /**
     * Engine-reported ends drive the latch: two mismatch ends, then a READY session, reset it; three
     * mismatch ends in a row then latch on the third, a fourth adds nothing, and clear() unlatches.
     */
    @Test
    fun threeMismatchEndsInARowLatchAndAReadySessionResetsTheStreak() {
        val r = rig()
        val latch = PipeVersionLatch()
        fun mismatch(): Boolean {
            mismatchedHello(r, version = 1)
            val end = r.awaitEnd(timeoutMs = 7_000).end
            assertTrue(end.versionMismatch)
            return latch.onEnd(end)
        }
        assertFalse(mismatch())
        assertFalse(mismatch())
        assertEquals(2, latch.strikes)

        Poll.until("engine idle") { !r.engine.active }
        r.ready()
        r.engine.end(r.token)
        val ready = r.awaitEnd().end
        assertTrue(ready.ready)
        assertFalse(latch.onEnd(ready))
        assertEquals("a READY session resets the streak", 0, latch.strikes)

        assertFalse(mismatch())
        assertFalse(mismatch())
        assertTrue("the third in a row latches", mismatch())
        assertTrue(latch.latched)
        assertFalse("already latched", mismatch())
        assertTrue(latch.latched)
        latch.clear()
        assertFalse(latch.latched)
    }

    private fun norm(text: String): String = toHex(hex(text))
}
