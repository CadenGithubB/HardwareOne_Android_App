package com.hardwareone.console.pipe

import com.hardwareone.console.pipe.PipeSession.Rx
import com.hardwareone.console.pipe.PipeSession.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The firmware 1.0 extension rules of inner protocol 1 (BLE_PhonePipeCore.h, hw1peer inner.py),
 * where the X1/X2 vectors leave gaps: must-understand header and flag bits (RESET 19), reserved bits
 * ignored, UNSUPPORTED for unknown ops after READY (and never answered), message sizes as minimums,
 * unknown error codes and CLOSE reasons as failures, and the capability word's AND.
 */
class PipeSessionExtensionTest {

    private val buf = ByteArray(512)

    private fun ready(console: RecordingConsole? = null, caps: Long = 3, flags: Int = 1, relayOn: Boolean = true): PipeRig {
        val rig = PipeRig(console = console, consoleWanted = console != null, relayOn = relayOn)
        assertEquals(Rx.ACCEPTED, rig.device.send(rig.session, Op.HELLO, 0, helloBody(rig.device.value, reserved = flags, caps = caps)))
        val ack = messagesOf(drain(rig.session)).single()
        assertEquals(Op.HELLO_ACK, ack.op)
        rig.device.value = u16(ack.body, 18)
        return rig
    }

    private fun failureFrame(s: PipeSession): String? {
        val n = s.failureFrame(buf)
        return if (n == 0) null else toHex(buf.copyOf(n))
    }

    private fun reset(code: Int, seq: Long) = toHex(rawFrame(Op.RESET, 0, seq, F_BOTH, le16(code)))

    private fun assertMustUnderstand(s: PipeSession) {
        assertEquals(State.FAILED, s.state)
        assertEquals(PipeError.MUST_UNDERSTAND, s.error)
        assertEquals(19, s.errorCode)
        assertEquals(PipeSession.EndKind.FAILED, s.endKind)
    }

    private fun messages(rig: PipeRig) = messagesOf(drain(rig.session)).map { Triple(it.op, it.id, toHex(it.body)) }

    // ---- must-understand bits ------------------------------------------------------------------

    @Test
    fun eachMustUnderstandHeaderBitFailsTheSessionWithReset19() {
        for (bit in listOf(0x10, 0x20, 0x40, 0x80)) {
            val rig = ready()
            val s = rig.session
            assertEquals(Rx.REJECTED, deliver(s, rig.device.frame(Op.PING, 0, F_BOTH or bit, hex("01020304"))))
            assertMustUnderstand(s)
            assertEquals("bit $bit", reset(19, 1), failureFrame(s))
        }
        // On DATA too, and before READY (no HELLO_ACK went out: nothing to send).
        val data = ready().also { it.open(1) }
        assertEquals(Rx.REJECTED, deliver(data.session, data.device.frame(Op.DATA, 1, 0x80, bytes(4, 1))))
        assertMustUnderstand(data.session)
        val early = PipeRig()
        val hello = early.device.frames(Op.HELLO, 0, helloBody(early.device.value)).single().also { it[10] = (F_BOTH or 0x10).toByte() }
        assertEquals(Rx.REJECTED, deliver(early.session, hello))
        assertMustUnderstand(early.session)
        assertNull(failureFrame(early.session))
    }

    @Test
    fun mustUnderstandFlagBitsInHelloAndLinkStateFailWith19() {
        for (bit in listOf(0x40, 0x80)) {
            val rig = PipeRig()
            assertEquals(Rx.REJECTED, rig.device.send(rig.session, Op.HELLO, 0, helloBody(rig.device.value, reserved = 1 or bit)))
            assertMustUnderstand(rig.session)
            assertNull("before HELLO_ACK there is no RESET to send", failureFrame(rig.session))
            assertTrue(drain(rig.session).isEmpty())

            val live = ready()
            assertEquals(Rx.REJECTED, live.device.send(live.session, Op.LINK_STATE, 0, le32((1 or bit).toLong())))
            assertMustUnderstand(live.session)
            assertEquals(reset(19, 1), failureFrame(live.session))
        }
    }

    // ---- reserved bits ignored ---------------------------------------------------------------

    @Test
    fun reservedHeaderBitsAndByte11AreIgnored() {
        val rig = ready()
        val s = rig.session
        rig.open(1)
        // PING with flag bits 2-3 and byte 11 set: PONG.
        val ping = rawFrame(Op.PING, 0, rig.device.seq++, F_BOTH or 0x0c, hex("0a0b0c0d"), reserved = 0x5a)
        assertEquals(Rx.ACCEPTED, deliver(s, ping))
        val first = messages(rig).filter { it.first == Op.PONG } // an unsent PONG would take the next cookie
        // DATA with reserved bits: still DATA (no FIRST/LAST), accepted.
        assertEquals(Rx.ACCEPTED, deliver(s, rawFrame(Op.DATA, 1, rig.device.seq++, 0x04, bytes(5, 7), reserved = 0xff)))
        assertEquals(5, s.find(1)!!.downBuffered)
        // A control message in two fragments, each with a reserved bit.
        assertEquals(Rx.ACCEPTED, deliver(s, rawFrame(Op.PING, 0, rig.device.seq++, F_FIRST or 0x08, hex("1112"))))
        assertEquals(Rx.ACCEPTED, deliver(s, rawFrame(Op.PING, 0, rig.device.seq++, F_LAST or 0x04, hex("1314"))))
        assertEquals(listOf(Triple(Op.PONG, 0, "0a0b0c0d"), Triple(Op.PONG, 0, "11121314")), first + messages(rig).filter { it.first == Op.PONG })
        assertEquals(State.READY, s.state)
        // What the phone sends keeps bits 2-7 and byte 11 at zero (messagesOf checks both).
    }

    @Test
    fun unknownOrdinaryFlagBitsAreIgnored() {
        val console = RecordingConsole()
        val rig = ready(console, flags = 0x3f)
        val s = rig.session
        assertEquals(PipeWire.P4_CONSOLE_OFFERED, s.deviceFlags)
        // LINK_STATE: unknown bits 1-5 and bytes 1-3 ignored.
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.LINK_STATE, 0, hex("3effffff")))
        assertEquals(0, s.deviceFlags)
        assertFalse(s.consoleOffered)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.LINK_STATE, 0, hex("0f000000")))
        assertTrue(s.consoleOffered)
        assertEquals(State.READY, s.state)
        assertTrue(drain(s).isEmpty())
    }

    // ---- UNSUPPORTED -------------------------------------------------------------------------

    @Test
    fun unknownOpAfterReadyIsAnsweredUnsupportedAndSkipped() {
        val rig = ready()
        val s = rig.session
        assertEquals(Rx.ACCEPTED, rig.device.send(s, 0x40, 0, hex("010203")))
        assertEquals(listOf(Triple(Op.UNSUPPORTED, 0, "40000000")), messages(rig))
        // Any stream id, opened or not: the answer names it, nothing else changes.
        assertEquals(Rx.ACCEPTED, rig.device.send(s, 0x41, 7))
        assertEquals(listOf(Triple(Op.UNSUPPORTED, 0, "41000700")), messages(rig))
        // A fragmented unknown op (a whole control message, up to 272 bytes) is reassembled, then answered.
        rig.device.value = 20
        assertEquals(Rx.ACCEPTED, rig.device.send(s, 0x7f, 0, bytes(272, 9)))
        rig.device.value = s.value
        assertEquals(listOf(Triple(Op.UNSUPPORTED, 0, "7f000000")), messages(rig))
        assertEquals(3, s.unknownSkipped)
        assertEquals(State.READY, s.state)
        // Still bounded: 273 bytes of an unknown op is a protocol error.
        assertEquals(Rx.REJECTED, rig.device.send(s, 0x7e, 0, bytes(273, 9)))
        assertEquals(PipeError.BAD_PROTOCOL, s.error)
    }

    @Test
    fun unsupportedAnswersCoalesceSoAFloodNeverOverrunsTheQueue() {
        val rig = ready()
        val s = rig.session
        for (op in 0x40..0x4f) assertEquals(Rx.ACCEPTED, rig.device.send(s, op, 0))
        assertEquals(1, s.queuedControl)
        assertEquals(listOf(Triple(Op.UNSUPPORTED, 0, "4f000000")), messages(rig))
        assertEquals(16, s.unknownSkipped)
        // The worst legal queue (3 per slot + PING, PONG, LINK_STATE, UNSUPPORTED) is 13.
        assertEquals(13, PipeWire.CONTROL_QUEUE)
    }

    @Test
    fun unknownOpBeforeReadyIsAProtocolError() {
        val rig = PipeRig()
        assertEquals(Rx.REJECTED, rig.device.send(rig.session, 0x40, 0))
        assertEquals(PipeError.BAD_PROTOCOL, rig.session.error)
        val onStream = PipeRig()
        assertEquals(Rx.REJECTED, onStream.device.send(onStream.session, 0x40, 3))
        assertEquals(PipeError.BAD_PROTOCOL, onStream.session.error)
    }

    @Test
    fun receivedUnsupportedIsCountedAndNeverAnswered() {
        val rig = ready()
        val s = rig.session
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.UNSUPPORTED, 0, hex("40000000")))
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.UNSUPPORTED, 0, hex("41000500 ffff")))
        assertTrue(drain(s).isEmpty())
        assertEquals(2, s.peerUnsupported)
        assertEquals(0x41, s.lastPeerUnsupported)
        assertEquals(0, s.unknownSkipped)
        assertEquals(State.READY, s.state)
        // Shorter than 4 bytes, or on a stream: protocol errors.
        val short = ready()
        assertEquals(Rx.REJECTED, short.device.send(short.session, Op.UNSUPPORTED, 0, hex("400000")))
        assertEquals(PipeError.BAD_PROTOCOL, short.session.error)
        val stream = ready().also { it.open(1) }
        assertEquals(Rx.REJECTED, stream.device.send(stream.session, Op.UNSUPPORTED, 1, hex("40000000")))
        assertEquals(PipeError.BAD_PROTOCOL, stream.session.error)
        // Before READY too.
        val early = PipeRig()
        assertEquals(Rx.REJECTED, early.device.send(early.session, Op.UNSUPPORTED, 0, hex("40000000")))
    }

    // ---- sizes are minimums ------------------------------------------------------------------

    @Test
    fun longerThanMinimumBodiesAreReadUpToTheKnownFields() {
        // HELLO of 24 bytes: answered, the extra bytes ignored.
        val hello = PipeRig()
        assertEquals(Rx.ACCEPTED, hello.device.send(hello.session, Op.HELLO, 0, helloBody(hello.device.value) + bytes(8, 0xc0)))
        assertEquals(PipeWire.HELLO_ACK_SIZE, messagesOf(drain(hello.session)).single().body.size)
        // A 12-byte (pre-1.0) HELLO is BAD_PROTOCOL.
        val old = PipeRig()
        assertEquals(Rx.REJECTED, old.device.send(old.session, Op.HELLO, 0, helloBody(old.device.value).copyOf(12)))
        assertEquals(PipeError.BAD_PROTOCOL, old.session.error)

        val rig = ready()
        val s = rig.session
        // OPEN with 3 bytes after its host.
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443) + hex("aabbcc")))
        assertEquals(PipeTarget.IPV4, rig.admitted.single().type)
        assertTrue(s.connected(1, 1))
        drain(s)
        // CREDIT and FIN of 8 bytes, PING of 8 (PONG echoes 4), LINK_STATE of 8, CLOSE of 4.
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.CREDIT, 1, le32(2048) + bytes(4, 0xee)))
        assertEquals(2048L, s.find(1)!!.peerLimit)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.FIN, 1, le32(0) + bytes(4, 0xee)))
        assertTrue(s.find(1)!!.peerFin)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.PING, 0, hex("0102030405060708")))
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.LINK_STATE, 0, hex("01000000 ffffffff")))
        assertEquals(listOf(Triple(Op.PONG, 0, "01020304")), messages(rig))
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.CLOSE, 1, hex("0000 9999")))
        assertEquals(listOf(Triple(Op.CLOSE_ACK, 1, "")), messages(rig))
        // A stream RESET and the session RESET with extra bytes.
        rig.open(2)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.RESET, 2, hex("0b00 1234")))
        assertNull(s.find(2))
        assertEquals(State.READY, s.state)
        assertEquals(Rx.REJECTED, rig.device.send(s, Op.RESET, 0, hex("1200 1234 5678")))
        assertEquals(PipeError.PAUSED, s.error)
        assertEquals(PipeSession.EndKind.PEER_RESET, s.endKind)
    }

    @Test
    fun longerPongAndCloseAckAreAccepted() {
        val rig = ready(random = FakeRandom(PHONE_NONCE, hex("c1c2c3c4")))
        val s = rig.session
        assertTrue(s.ping(1))
        drain(s)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.PONG, 0, hex("c1c2c3c4 00")))
        assertFalse(s.pingOutstanding)

        val console = RecordingConsole()
        val c = ready(console)
        assertEquals(Rx.ACCEPTED, c.device.send(c.session, Op.OPEN, 1, consoleOpenBody()))
        drain(c.session)
        assertTrue(c.session.consoleClose(PipeConsoleClose.NORMAL))
        drain(c.session)
        assertEquals(Rx.ACCEPTED, c.device.send(c.session, Op.CLOSE_ACK, 1, hex("0000")))
        assertEquals(listOf(Triple(1, PipeSession.EndHow.LOCAL_CLOSE, 0)), console.endList())
        assertEquals(State.READY, c.session.state)
    }

    private fun ready(random: FakeRandom): PipeRig {
        val rig = PipeRig(random = random)
        rig.hello()
        return rig
    }

    // ---- unknown codes and CLOSE reasons -----------------------------------------------------

    @Test
    fun unknownStreamResetCodeEndsTheStreamAsAFailureAndZeroIsAProtocolError() {
        val ends = ArrayList<PipeSession.StreamEnd>()
        val outcomes = ArrayList<Pair<PipeSession.Outcome, PipeError?>>()
        val device = Device(512)
        val s = PipeSession(512, 0, { null }, FakeRandom(PHONE_NONCE), outcome = { o, e, _ -> outcomes += o to e }, streamEnd = { ends += it })
        assertEquals(Rx.ACCEPTED, device.send(s, Op.HELLO, 0, helloBody(512)))
        drain(s)
        assertEquals(Rx.ACCEPTED, device.send(s, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443)))
        assertTrue(s.connected(1, 1))
        drain(s)
        assertEquals(Rx.ACCEPTED, device.send(s, Op.RESET, 1, le16(42)))
        assertNull(s.find(1))
        assertEquals("reset:42", ends.single().how)
        assertTrue(ends.single().byPeer)
        assertEquals(PipeSession.Outcome.PEER_RESET to null, outcomes.last())
        assertEquals(State.READY, s.state)
        assertTrue(drain(s).isEmpty())

        val zero = ready().also { it.open(1) }
        assertEquals(Rx.REJECTED, zero.device.send(zero.session, Op.RESET, 1, le16(0)))
        assertEquals(PipeError.BAD_PROTOCOL, zero.session.error)
    }

    @Test
    fun unknownSessionResetCodeIsThePeersEndWithoutAName() {
        for (code in listOf(20, 42, 0xffff)) {
            val rig = ready()
            assertEquals(Rx.REJECTED, rig.device.send(rig.session, Op.RESET, 0, le16(code)))
            val s = rig.session
            assertEquals(PipeSession.EndKind.PEER_RESET, s.endKind)
            assertEquals(PipeError.OTHER, s.error)
            assertEquals(code, s.errorCode)
            assertNull("the P4 ended it: nothing to send", failureFrame(s))
        }
        // Before READY as well (a P4 ending the link in place of HELLO).
        val early = PipeRig()
        assertEquals(Rx.REJECTED, early.device.send(early.session, Op.RESET, 0, le16(42)))
        assertEquals(PipeSession.EndKind.PEER_RESET, early.session.endKind)
        assertEquals(42, early.session.errorCode)
        // Code 0 is a protocol error before and after READY.
        for (rig in listOf(PipeRig(), ready())) {
            assertEquals(Rx.REJECTED, rig.device.send(rig.session, Op.RESET, 0, le16(0)))
            assertEquals(PipeSession.EndKind.FAILED, rig.session.endKind)
            assertEquals(PipeError.BAD_PROTOCOL, rig.session.error)
        }
    }

    @Test
    fun unknownCloseReasonsCloseTheStreamWithAnError() {
        val ends = ArrayList<PipeSession.StreamEnd>()
        val console = RecordingConsole()
        val device = Device(512)
        val s = PipeSession(512, 0, { null }, FakeRandom(PHONE_NONCE), streamEnd = { ends += it }, console = console, consoleWanted = true)
        val out = ArrayList<WireFrame>()
        assertEquals(Rx.ACCEPTED, device.send(s, Op.HELLO, 0, helloBody(512, reserved = 1)))
        out += drain(s)
        // A live relay: reason 7 (relay knows 0..1).
        assertEquals(Rx.ACCEPTED, device.send(s, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443)))
        assertTrue(s.connected(1, 1))
        out += drain(s)
        assertEquals(Rx.ACCEPTED, device.send(s, Op.CLOSE, 1, le16(7)))
        assertEquals("close:7", ends.last().how)
        // The console: reason 9 (it knows 0..5) reaches the sink with its number.
        assertEquals(Rx.ACCEPTED, device.send(s, Op.OPEN, 2, consoleOpenBody()))
        out += drain(s)
        assertEquals(Rx.ACCEPTED, device.send(s, Op.CLOSE, 2, le16(9)))
        assertEquals(listOf(Triple(2, PipeSession.EndHow.PEER_CLOSE, 9)), console.endList())
        // A retired id: any reason gets CLOSE_ACK.
        assertEquals(Rx.ACCEPTED, device.send(s, Op.CLOSE, 1, le16(0xffff)))
        out += drain(s)
        val acks = messagesOf(out).map { it.op to it.id }
        assertEquals(listOf(Op.CLOSE_ACK to 1, Op.CLOSE_ACK to 2, Op.CLOSE_ACK to 1), acks.filter { it.first == Op.CLOSE_ACK })
        assertEquals(State.READY, s.state)
    }

    @Test
    fun localControlsNeverSendAnUnknownCode() {
        val rig = ready().also { it.open(1) }
        val s = rig.session
        for (call in listOf<() -> Unit>({ s.endSession(PipeError.OTHER) }, { s.resetStream(1, PipeError.OTHER) })) {
            try {
                call()
                fail("OTHER accepted")
            } catch (expected: IllegalArgumentException) {
            }
        }
        assertEquals(State.READY, s.state)
        assertNull(PipeError.of(0))
        assertNull(PipeError.of(20))
        assertEquals(PipeError.MUST_UNDERSTAND, PipeError.of(19))
        assertEquals(PipeError.OTHER, PipeError.received(42))
        // 19 can go out as an ordinary code (a stream the phone fails for a must-understand reason).
        s.resetStream(1, PipeError.MUST_UNDERSTAND)
        assertEquals(listOf(Triple(Op.RESET, 1, "1300")), messages(rig).filter { it.first == Op.RESET })
    }

    @Test
    fun errorLabelsAndUserText() {
        assertEquals("must-understand", PipeError.MUST_UNDERSTAND.label)
        assertEquals("paused", PipeError.labelOf(18))
        assertEquals("other", PipeError.labelOf(42))
        assertEquals("other", PipeError.OTHER.label)
        assertEquals("The device uses a link feature this app does not know: update the app", PipeError.userText(19))
        assertTrue(PipeError.userText(42)!!.contains("other"))
        assertNull(PipeError.userText(18))
        assertNull(PipeError.userText(0))
    }

    // ---- capability word ---------------------------------------------------------------------

    @Test
    fun helloAckAnnouncesOnlyWhatThisSessionImplements() {
        val withConsole = ready(RecordingConsole(), caps = 3)
        assertEquals(3L, withConsole.session.localCaps)
        assertEquals(3L, withConsole.session.caps)
        val relayOnly = PipeRig()
        assertEquals(Rx.ACCEPTED, relayOnly.device.send(relayOnly.session, Op.HELLO, 0, helloBody(relayOnly.device.value)))
        val ack = messagesOf(drain(relayOnly.session)).single()
        assertEquals("no console sink: relay only", 1L, u32(ack.body, 20))
        assertEquals(1L, relayOnly.session.caps)
        assertEquals(3L, relayOnly.session.deviceCaps)
    }

    @Test
    fun unknownCapsBitsAreIgnored() {
        val rig = ready(RecordingConsole(), caps = 0x80000103)
        assertEquals(3L, rig.session.caps)
        assertEquals(0x80000103L, rig.session.deviceCaps)
        assertTrue(rig.session.consoleOffered)
    }

    @Test
    fun withoutTheCommonConsoleBitThereIsNoConsole() {
        val console = RecordingConsole()
        val rig = ready(console, caps = 1, flags = 1)
        val s = rig.session
        assertEquals(1L, s.caps)
        assertFalse("CONSOLE_OFFERED reads 0", s.consoleOffered)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.OPEN, 1, consoleOpenBody()))
        assertEquals(Triple(Op.OPEN_ERR, 1, "1000"), messages(rig).first())
        assertTrue(console.opens.isEmpty())
        // Relay still works.
        rig.open(2)
        assertTrue(s.find(2)!!.live)
        assertEquals(State.READY, s.state)
    }

    @Test
    fun withoutTheCommonRelayBitNoRelayOpenIsAdmitted() {
        val console = RecordingConsole()
        val rig = ready(console, caps = 2, flags = 1)
        val s = rig.session
        assertEquals(2L, s.caps)
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443)))
        assertEquals(Triple(Op.OPEN_ERR, 1, "1000"), messages(rig).first())
        assertTrue("never asked admission", rig.admitted.isEmpty())
        // The console still opens.
        assertEquals(Rx.ACCEPTED, rig.device.send(s, Op.OPEN, 2, consoleOpenBody()))
        assertEquals(listOf(2), console.opens)
        // A P4 announcing nothing: neither.
        val none = ready(RecordingConsole(), caps = 0)
        assertEquals(0L, none.session.caps)
        assertFalse(none.session.consoleOffered)
        assertEquals(Rx.ACCEPTED, none.device.send(none.session, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443)))
        assertEquals(Triple(Op.OPEN_ERR, 1, "1000"), messages(none).first())
    }
}
