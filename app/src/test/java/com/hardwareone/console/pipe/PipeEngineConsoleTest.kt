package com.hardwareone.console.pipe

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The v2 console stream through the real [PipeEngine] on its own threads ([SecureRig]): the P4's
 * OPEN of address type 4 (firmware-009 §5.1, §6.2 #4) becomes a [ConsoleEndpoint], never a socket,
 * published through `onConsole` from its OPEN_OK until it ends; the P4's records are decoded inline
 * on the engine thread and reach the listener in stream order, the close last; the app's COMMAND and
 * BINARY records go out within the P4's credit and a send that does not fit hears when room frees;
 * the phone's CLOSE 0 is followed by a LINK_STATE (§6.2 #3); a malformed P4 record is answered with
 * stream RESET 1 (§6.2 #6); relay operations never touch the console; and the lifecycle's pause ends
 * the session with RESET 18. Records are written out here from §5.2, never from [ConsoleRecords].
 */
class PipeEngineConsoleTest {
    private val rigs = CopyOnWriteArrayList<SecureRig>()

    @After
    fun closeRigs() {
        rigs.forEach { it.close() }
    }

    /** A console stream's listener as the app's transport sets it: at once, from inside onConsole. */
    private class Recorder : ConsoleStreamListener {
        val events = CopyOnWriteArrayList<String>()
        val raw = CopyOnWriteArrayList<ConsoleEvent>()
        val threads = CopyOnWriteArrayList<String>()

        override fun onEvent(event: ConsoleEvent) {
            raw += event
            events += V2Phone.describe(event)
            threads += Thread.currentThread().name
        }

        override fun onCreditAvailable() {
            events += "credit"
        }

        override fun onClosed(reason: Int?) {
            events += "closed:$reason"
        }
    }

    private fun rig(console: Boolean = true): Pair<SecureRig, Recorder> {
        val r = SecureRig().also { rigs += it }
        r.gate.console = console
        val rec = Recorder()
        r.onConsoleHook = { h -> h?.setListener(rec) }
        return r to rec
    }

    /** `type u8 ‖ flags u8 ‖ len u16 ‖ payload` (§5.2). */
    private fun record(type: Int, flags: Int, payload: ByteArray) = byteArrayOf(type.toByte(), flags.toByte()) + le16(payload.size) + payload

    /** The console OPEN body: `limit u32 | port u16 | type u8 = 4 | len u8 = 0`. */
    private fun consoleOpen(limit: Long = 4096, port: Int = 1) = le32(limit) + le16(port) + byteArrayOf(4, 0)

    private val info = ascii("{\"v\":1,\"fw\":\"0.0.0-test\",\"model\":\"HardwareOne\",\"line\":511,\"bin\":489,\"auth\":true,\"resume\":false}")

    /** OPEN of console stream [id], its OPEN_OK 4096 at once, and the published handle. */
    private fun openConsole(r: SecureRig, id: Int, limit: Long = 4096): ConsoleStreamHandle {
        val published = r.consoles.size
        r.send(Op.OPEN, id, consoleOpen(limit))
        val ok = r.await("OPEN_OK $id") { it.op == Op.OPEN_OK && it.id == id }
        assertArrayEquals("OPEN_OK 4096 (§6.2 #4)", le32(4096), ok.body)
        Poll.until("console $id published") { r.consoles.size == published + 1 }
        val h = r.consoles.last()!!
        assertEquals(id, h.streamId)
        assertEquals(r.token, h.session)
        return h
    }

    @Test
    fun aConsoleOpenIsAnsweredAtOnceNeverConnectsAndDeliversItsRecordsInOrder() {
        val (r, rec) = rig()
        r.ready()
        assertEquals("HELLO_ACK flags: RELAY_ON | CONSOLE_WANTED", 3, r.sync().first { it.op == Op.HELLO_ACK }.body[17].toInt())
        val h = openConsole(r, 1)
        assertEquals("no TCP connect for the console", 0, r.connector.calls.size)
        assertTrue("admit never judges a console OPEN", r.gate.seen.isEmpty())
        assertTrue(r.engine.currentStats.consoleOpen)
        assertEquals("the console is no relay stream", 0, r.engine.currentStats.liveStreams)
        assertTrue("toString names no address", h.toString().startsWith("ConsoleEndpoint(session="))

        r.data(1, record(0x01, 0, info))
        r.data(1, record(0x02, 1, ascii("hello ")) + record(0x02, 0, ascii("world")))
        r.data(1, record(0x04, 0, ascii("{\"kind\":\"system\"}")))
        Poll.until("three events") { rec.events.size == 3 }
        assertEquals(listOf("INFO ${info.size}", "TEXT 11", "CARD 17"), rec.events.toList())
        assertEquals(ConsoleEvent.Text("hello world"), rec.raw[1])
        assertTrue("delivered inline on the engine thread: ${rec.threads}", rec.threads.all { it == "pipe-engine" })

        // The P4's CLOSE 3 (console off): the listener hears 3, the handle is cleared, CLOSE_ACK.
        r.send(Op.CLOSE, 1, le16(3))
        r.await("CLOSE_ACK") { it.op == Op.CLOSE_ACK && it.id == 1 }
        Poll.until("closed") { rec.events.lastOrNull() == "closed:3" }
        assertEquals(listOf(h, null), r.consoles.toList())
        assertEquals(SendResult.CLOSED, h.sendCommand(ascii("status")))
        assertFalse(r.engine.currentStats.consoleOpen)
        assertTrue("the session carries on", r.ends.isEmpty())
        r.awaitQuiet()
        r.assertWellFormed(487)
    }

    @Test
    fun commandsGoOutWithinThePrecreditAndARefusedSendHearsWhenRoomFrees() {
        val (r, rec) = rig()
        r.ready()
        // The P4 grants exactly one 10-byte record: `81 00 0600 status`.
        val h = openConsole(r, 1, limit = 10)
        assertEquals(SendResult.OK, h.sendCommand(ascii("status")))
        val first = r.await("COMMAND") { it.op == Op.DATA && it.id == 1 }
        assertEquals("8100" + "0600" + toHex(ascii("status")), toHex(first.body))
        // Nothing more may leave now: whole BINARY records (493 B) fill the 4 KiB ring, then one does not fit.
        val frame = hex("004857314f544101") + ByteArray(481) { it.toByte() }
        assertEquals(489, frame.size)
        val accepted = generateSequence { h.sendBinary(frame) }.takeWhile { it == SendResult.OK }.count()
        assertEquals("4096 / 493", 8, accepted)
        assertEquals(SendResult.NO_CREDIT, h.sendBinary(frame))
        r.settle(150)
        assertEquals("nothing beyond the P4's credit", 10, r.dataBytes(1))
        // The P4 consumed the COMMAND and grants consumed + 4096: the ring drains and the refusal is answered.
        r.credit(1, 10 + 4096)
        Poll.until("onCreditAvailable") { rec.events.contains("credit") }
        assertEquals(SendResult.OK, h.sendBinary(frame))
        Poll.until("every byte within the credit") { r.dataBytes(1) == 10 + 4096 }
        val records = r.dataOf(1)
        assertEquals("BINARY records whole and in order", "8200" + "e901" + toHex(frame), toHex(records.copyOfRange(10, 10 + 493)))
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun thePhonesCloseIsClose0ThenALinkStateAndTheP4MayOpenAgain() {
        val (r, rec) = rig()
        r.ready()
        val h = openConsole(r, 1)
        r.awaitQuiet()
        h.close()
        val close = r.await("CLOSE 0") { it.op == Op.CLOSE && it.id == 1 }
        assertArrayEquals(le16(0), close.body)
        val ls = r.await("LINK_STATE after the close (§6.2 #3)") { it.op == Op.LINK_STATE }
        assertArrayEquals("the current flags, unchanged", le32(3), ls.body)
        assertTrue("CLOSE before LINK_STATE", close.sent.index < ls.sent.index)
        Poll.until("closed") { rec.events.contains("closed:null") }
        assertEquals(listOf(h, null), r.consoles.toList())
        h.close() // idempotent
        r.send(Op.CLOSE_ACK, 1)
        val h2 = openConsole(r, 2)
        assertEquals(2, h2.streamId)
        r.settle(150)
        assertEquals("one CLOSE in all", 1, r.frames(1, Op.CLOSE).size)
        assertEquals("closed once", 1, rec.events.count { it.startsWith("closed") })
        assertTrue(r.ends.isEmpty())
    }

    /**
     * A user detach: CONSOLE_WANTED falls, then the phone's CLOSE 0. The LINK_STATE carrying the fall
     * goes ahead of the CLOSE even inside the 1 s spacing (firmware-010 §2, precision 1); otherwise
     * the P4, still seeing CONSOLE_WANTED 1, would reopen after 2, 5 and 10 s.
     */
    @Test
    fun aDetachAnnouncesConsoleWantedZeroAheadOfItsClose0EvenInsideTheSpacing() {
        val (r, _) = rig()
        r.ready()
        val h = openConsole(r, 1)
        r.awaitQuiet()
        // A LINK_STATE goes out just before (relay switched off), so the next one falls inside the spacing.
        r.gate.relay = false
        r.engine.flagsChanged()
        r.await("LINK_STATE: CONSOLE_WANTED only") { it.op == Op.LINK_STATE && u32(it.body, 0) == 2L }
        r.gate.console = false
        h.close()
        val close = r.await("CLOSE 0") { it.op == Op.CLOSE && it.id == 1 }
        assertArrayEquals(le16(0), close.body)
        val fall = r.await("LINK_STATE 0") { it.op == Op.LINK_STATE && u32(it.body, 0) == 0L }
        assertTrue("CONSOLE_WANTED 0 announced ahead of the CLOSE 0", fall.sent.index < close.sent.index)
        r.send(Op.CLOSE_ACK, 1)
        r.settle(150)
        assertEquals("no LINK_STATE repeats the announced flags", 2, r.sync().count { it.op == Op.LINK_STATE })
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun aMalformedP4RecordIsAnsweredWithStreamReset1AfterWhatItCompleted() {
        val (r, rec) = rig()
        r.ready()
        val h = openConsole(r, 1)
        // INFO, then a second INFO in the same DATA: INFO is delivered, then the stream is reset.
        r.data(1, record(0x01, 0, info) + record(0x01, 0, info))
        val reset = r.await("RESET 1") { it.op == Op.RESET && it.id == 1 }
        assertArrayEquals(le16(PipeError.BAD_PROTOCOL.code), reset.body)
        Poll.until("closed") { rec.events.contains("closed:null") }
        assertEquals(listOf("INFO ${info.size}", "closed:null"), rec.events.toList())
        assertEquals(SendResult.CLOSED, h.sendCommand(ascii("status")))
        // The P4 treats it like its own CLOSE 1 and may open again; a CLOSE crossing the RESET gets CLOSE_ACK.
        r.send(Op.CLOSE, 1, le16(2))
        r.await("CLOSE_ACK for the reset id") { it.op == Op.CLOSE_ACK && it.id == 1 }
        openConsole(r, 2)
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun relayOperationsNeverTouchTheConsole() {
        val (r, rec) = rig()
        r.ready()
        val h = openConsole(r, 1)
        r.data(1, record(0x01, 0, info))
        val socket = r.openStream(2, 443)
        r.engine.vpnLost()
        r.await("RESET 2") { it.op == Op.RESET && it.id == 2 }
        Poll.until("relay socket closed") { socket.closed }
        r.engine.retarget {}
        r.engine.resetStreams(PipeError.TCP_IO)
        r.engine.recheckRoutes { false }
        r.engine.relayOff { r.gate.relay = false }
        r.settle(200)
        assertTrue("nothing ended stream 1", r.sync().none { it.id == 1 && (it.op == Op.RESET || it.op == Op.CLOSE || it.op == Op.OPEN_ERR) })
        assertEquals(SendResult.OK, h.sendCommand(ascii("uptime")))
        r.data(1, record(0x02, 0, ascii("OK")))
        Poll.until("the console still delivers") { rec.events.contains("TEXT 2") }
        assertTrue(r.engine.currentStats.consoleOpen)
        assertEquals(listOf(h), r.consoles.toList())
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun anUnwantedConsoleIsRefusedWith16AndALinkStateAndWantedAgainItOpens() {
        val (r, rec) = rig(console = false)
        r.ready()
        assertEquals("HELLO_ACK flags: RELAY_ON only", 1, r.sync().first { it.op == Op.HELLO_ACK }.body[17].toInt())
        r.send(Op.OPEN, 1, consoleOpen())
        val err = r.await("OPEN_ERR 16") { it.op == Op.OPEN_ERR && it.id == 1 }
        assertArrayEquals(le16(PipeError.SERVICE_OFF.code), err.body)
        val ls = r.await("LINK_STATE after the refusal") { it.op == Op.LINK_STATE }
        assertArrayEquals(le32(1), ls.body)
        assertTrue(r.consoles.isEmpty())
        // The app wants it now: LINK_STATE 3 (spaced 1 s from the first), then the P4's OPEN is accepted.
        r.gate.console = true
        r.engine.flagsChanged()
        val wanted = r.await("LINK_STATE 3", timeoutMs = 3_000) { it.op == Op.LINK_STATE && u32(it.body, 0) == 3L }
        // Spaced from the first one's queue time, the send opportunity that sent the OPEN_ERR (erratum 7).
        assertTrue("1 s from the first", wanted.sent.atMs - err.sent.atMs >= PipeWire.LINK_STATE_SPACING_MS - 5)
        openConsole(r, 2)
        assertTrue(rec.events.isEmpty())
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun aPortOtherThan1Gets17AndASecondConsoleGets9() {
        val (r, _) = rig()
        r.ready()
        r.send(Op.OPEN, 1, consoleOpen(port = 2))
        assertArrayEquals(le16(PipeError.UNSUPPORTED.code), r.await("OPEN_ERR 17") { it.op == Op.OPEN_ERR && it.id == 1 }.body)
        openConsole(r, 2)
        r.send(Op.OPEN, 3, consoleOpen())
        assertArrayEquals(le16(PipeError.BUSY.code), r.await("OPEN_ERR 9") { it.op == Op.OPEN_ERR && it.id == 3 }.body)
        assertEquals(1, r.consoles.size)
        assertTrue(r.ends.isEmpty())
    }

    @Test
    fun theP4sLinkStateCarriesConsoleOfferedAndAnUndefinedBitEndsTheSession() {
        val (r, _) = rig()
        r.ready()
        assertEquals(false, r.engine.currentStats.consoleOffered)
        r.send(Op.LINK_STATE, 0, le32(1))
        Poll.until("console offered") { r.engine.currentStats.consoleOffered == true }
        r.send(Op.LINK_STATE, 0, le32(0))
        Poll.until("console no longer offered") { r.engine.currentStats.consoleOffered == false }
        r.send(Op.LINK_STATE, 0, le32(2))
        val end = r.awaitEnd()
        assertEquals(PipeError.BAD_PROTOCOL, end.end.error)
        assertNull("no console stats once the session ended", r.engine.currentStats.consoleOffered)
    }

    @Test
    fun thePauseEndsTheSessionWithReset18AndClosesTheConsole() {
        val (r, rec) = rig()
        r.ready()
        val h = openConsole(r, 1)
        r.awaitQuiet()
        val mark = r.link.sent.size
        r.engine.pause()
        val end = r.awaitEnd()
        assertEquals(PipeEnd(r.token, PipeEndKind.CANCELLED, PipeError.PAUSED, unsettled = false, authenticated = true, ready = true), end.end)
        val reset = r.sync().single { it.sent.index == mark }
        assertEquals(toHex(rawFrame(Op.RESET, 0, reset.seq, F_BOTH, le16(18))), toHex(reset.bytes))
        Poll.until("closed") { rec.events.contains("closed:null") }
        assertEquals(listOf(h, null), r.consoles.toList())
        assertEquals(SendResult.CLOSED, h.sendBinary(hex("004857314f544101") + ByteArray(5)))
    }

    /**
     * The order PipeRuntime.stop and forget rely on: the session ends first, then the console link
     * is cleared, whose collectors drop CONSOLE_WANTED. A flag change after the pause queues no
     * LINK_STATE, so nothing is outstanding to keep the stream-0 RESET 18 from going out.
     */
    @Test
    fun aFlagChangeAfterThePauseCannotHoldBackItsReset18() {
        val (r, rec) = rig()
        r.ready()
        openConsole(r, 1)
        r.awaitQuiet()
        val mark = r.link.sent.size
        r.engine.pause()
        r.gate.console = false
        r.engine.flagsChanged()
        val end = r.awaitEnd()
        assertEquals(PipeEnd(r.token, PipeEndKind.CANCELLED, PipeError.PAUSED, unsettled = false, authenticated = true, ready = true), end.end)
        val after = r.sync().filter { it.sent.index >= mark }
        assertEquals("the RESET 18 only, no LINK_STATE", listOf(Op.RESET to 0), after.map { it.op to it.id })
        assertArrayEquals(le16(PipeError.PAUSED.code), after.single().body)
        Poll.until("closed") { rec.events.contains("closed:null") }
    }

    @Test
    fun oneHundredFiftySecondsOfSilenceEndTheSession() {
        val (r, _) = rig()
        r.ready()
        r.awaitQuiet()
        r.suspendFor(PipeWire.SILENCE_MS)
        val end = r.awaitEnd()
        assertEquals(PipeError.DEADLINE, end.end.error)
        assertEquals(PipeEndKind.PROTOCOL, end.end.kind)
        val reset = r.sync().last()
        assertEquals(listOf(Op.RESET, 0, PipeError.DEADLINE.code), listOf(reset.op, reset.id, u16(reset.body, 0)))
    }
}
