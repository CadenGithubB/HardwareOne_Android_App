package com.hardwareone.console.pipe

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The console endpoint ([PipeConsole]) on a [PipeSession] with CONSOLE_WANTED on, and through a
 * running [PipeEngine] ([SecureRig]): state, INFO, inbound records with MORE-chain reassembly and
 * BLOB/header pairing, COMMAND/BINARY queuing within the P4's credit, the phone's own CLOSE and
 * its CLOSE_ACK deadline, RESET 1 for a malformed record, and the LINK_STATE the switches drive.
 * Record bytes follow BLE_PhonePipeConsoleCore.h (the X4 fixture has the exhaustive vectors).
 */
class PipeConsoleTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val rigs = ArrayList<SecureRig>()

    @After
    fun tearDown() {
        scope.cancel()
        rigs.forEach { it.close() }
    }

    private fun collect(console: PipeConsole): MutableList<PipeConsole.Event> {
        val out = java.util.Collections.synchronizedList(ArrayList<PipeConsole.Event>())
        scope.launch { console.events.collect { out += it } }
        return out
    }

    private val info = """{"v":1,"fw":"0.0.0-test","model":"HardwareOne","line":511,"bin":489,"auth":true,"resume":false}"""

    private fun record(type: Int, payload: ByteArray, more: Boolean = false) = PipeRecords.encode(type, if (more) PipeRecords.MORE else 0, payload)

    /** A session READY with a console endpoint, the console stream 1 open (OPEN_OK drained). */
    private class Open(val console: PipeConsole, val rig: PipeRig)

    private fun open(console: PipeConsole = PipeConsole().apply { setWanted(true) }): Open {
        val rig = PipeRig(console = console, consoleWanted = true)
        rig.hello()
        console.linkState(ready = true, offered = true)
        assertEquals(PipeConsole.State.OPENING, console.state.value)
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.OPEN, 1, consoleOpenBody()))
        assertEquals(listOf("1110000001" to "00100000"), messagesOf(drain(rig.session)).map { "%02x%02x%04x".format(it.op, 0x10, it.id).take(10) to toHex(it.body) }.map { (_, b) -> "1110000001" to b })
        assertEquals(PipeConsole.State.OPEN, console.state.value)
        return Open(console, rig)
    }

    private fun Open.p4(bytes: ByteArray): List<WireMessage> {
        for (chunk in bytes.toList().chunked(500)) assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.DATA, 1, chunk.toByteArray()))
        return messagesOf(drain(rig.session))
    }

    @Test
    fun theSwitchDecidesTheFlagsAndTheStateFollowsTheLink() {
        val console = PipeConsole()
        assertFalse("off by default", console.wanted)
        assertEquals(PipeConsole.State.OFF, console.state.value)
        console.linkState(ready = true, offered = true)
        assertEquals(PipeConsole.State.OFF, console.state.value)
        console.setWanted(true)
        assertEquals(PipeConsole.State.OPENING, console.state.value)
        console.linkState(ready = true, offered = false)
        assertEquals(PipeConsole.State.NOT_OFFERED, console.state.value)
        console.linkState(ready = false, offered = false)
        assertEquals(PipeConsole.State.NOT_OFFERED, console.state.value)
        assertEquals(PipeConsole.Send.NOT_OPEN, console.sendCommand("status"))
        assertFalse(console.close())
        // Without a sink a session never wants a console; with one, CONSOLE_WANTED follows the switch.
        assertEquals(PipeWire.PHONE_RELAY_ON, PipeSession(512, 0, { null }, {}, consoleWanted = true).localFlags)
        assertEquals(PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED, PipeSession(512, 0, { null }, {}, console = console, consoleWanted = true).localFlags)
        assertEquals(0, PipeSession(512, 0, { null }, {}, console = console, relayOn = false).localFlags)
    }

    @Test
    fun inboundRecordsAreReassembledAndPublished() {
        val o = open()
        val events = collect(o.console)
        val text = ByteArray(1500) { ('a'.code + it % 26).toByte() }
        // A `fileread … bin` body: a BLOB chain that starts with its `@<id> out` header line, then
        // the framed JSON reply as an ordinary TEXT message (BLE_Server.cpp bleSendBinaryToSession).
        val blob = "@1f out 300\n".toByteArray() + ByteArray(300) { it.toByte() }
        val header = "@1f ok 23\n{\"enc\":\"raw\",\"len\":300}".toByteArray()
        val stream = record(PipeRecords.INFO, info.toByteArray()) +
            record(PipeRecords.TEXT, text.copyOf(1024), more = true) + record(PipeRecords.TEXT, text.copyOfRange(1024, 1500)) +
            record(PipeRecords.BLOB, blob) + record(PipeRecords.CARD, """{"t":"n"}""".toByteArray()) + record(PipeRecords.TEXT, header) +
            record(PipeRecords.MIRROR, "screen".toByteArray()) +
            record(0x40, ByteArray(3)) + // unknown: skipped
            record(PipeRecords.TEXT, "cut".toByteArray(), more = true) + record(PipeRecords.ABORT, ByteArray(0)) +
            record(PipeRecords.ABORT, ByteArray(0)) // stray: ignored
        val out = o.p4(stream)
        assertTrue("CREDIT only, no RESET: $out", out.all { it.op == Op.CREDIT })
        assertEquals("0.0.0-test", o.console.info.value?.firmware)
        assertEquals(511, o.console.info.value?.lineMax)
        val kinds = events.map { it::class.simpleName }
        assertEquals("each chain is its own event, in order", listOf("Opened", "Text", "Blob", "Card", "Text", "Mirror", "Abort"), kinds)
        assertArrayEquals(text, (events[1] as PipeConsole.Event.Text).data)
        assertArrayEquals(blob, (events[2] as PipeConsole.Event.Blob).data)
        assertArrayEquals(header, (events[4] as PipeConsole.Event.Text).data)
        assertEquals("cut", String((events[6] as PipeConsole.Event.Abort).partial))
        assertEquals(PipeRecords.TEXT, (events[6] as PipeConsole.Event.Abort).chainType)
    }

    @Test
    fun aMalformedRecordEndsTheStreamWithReset1AndTheP4MayReopen() {
        val o = open()
        val events = collect(o.console)
        // TEXT before INFO: info-order.
        val out = o.p4(record(PipeRecords.TEXT, "early".toByteArray()))
        assertEquals(listOf(Triple(Op.RESET, 1, "0100")), out.map { Triple(it.op, it.id, toHex(it.body)) })
        assertEquals(PipeConsole.State.OPENING, o.console.state.value)
        assertNull(o.console.info.value)
        val ended = events.last() as PipeConsole.Event.Ended
        assertEquals(PipeSession.EndHow.LOCAL_RESET, ended.how)
        assertEquals(1, ended.code)
        assertEquals(PipeSession.State.READY, o.rig.session.state)
        // A fresh stream starts afresh.
        assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.OPEN, 2, consoleOpenBody()))
        assertEquals(listOf(Op.OPEN_OK), messagesOf(drain(o.rig.session)).map { it.op })
        assertTrue(o.rig.session.consoleId == 2)
        assertEquals(PipeConsole.State.OPEN, o.console.state.value)
    }

    @Test
    fun commandsAndBinariesQueueWithinTheP4sCredit() {
        val o = open()
        o.p4(record(PipeRecords.INFO, info.toByteArray()))
        assertEquals(PipeConsole.Send.INVALID, o.console.sendCommand(""))
        assertEquals(PipeConsole.Send.INVALID, o.console.sendCommand("a\nb"))
        assertEquals(PipeConsole.Send.INVALID, o.console.sendBinary(ByteArray(20)))
        assertEquals(PipeConsole.Send.QUEUED, o.console.sendCommand("status"))
        o.console.drainTo(o.rig.session)
        val first = messagesOf(drain(o.rig.session)).filter { it.op == Op.DATA }
        assertEquals(listOf("81000600" + toHex("status".toByteArray())), first.map { toHex(it.body) })
        // 16 records of 515 B: whole records enter the session's 4 KiB console window as it frees,
        // the rest wait in the bounded outbox; the P4's credit paces them.
        val line = "x".repeat(PipeRecords.COMMAND_MAX)
        repeat(PipeConsole.OUTBOX_RECORDS) { assertEquals(PipeConsole.Send.QUEUED, o.console.sendCommand(line)) }
        assertEquals("the outbox is bounded", PipeConsole.Send.FULL, o.console.sendCommand("one more"))
        val s = o.rig.session
        o.console.drainTo(s)
        val bulk = messagesOf(drain(s)).filter { it.op == Op.DATA }.sumOf { it.body.size }
        assertEquals("seven whole records fit the window", 7 * 515, bulk)
        var rounds = 1
        while (s.find(1)!!.sent < 10L + 16L * 515L) {
            // The P4 reads them and grants more (its own cumulative limit): the rest follows.
            assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(s, Op.CREDIT, 1, le32(s.find(1)!!.sent + 4096L)))
            o.console.drainTo(s)
            drain(s)
            assertTrue(++rounds < 5)
        }
        assertEquals(3, rounds)
        assertEquals(10L + 16L * 515L, s.find(1)!!.sent)
        val frame = PipeRecords.otaFrame(0, ByteArray(10) { 7 })
        assertEquals(PipeConsole.Send.QUEUED, o.console.sendBinary(frame))
        o.console.drainTo(o.rig.session)
        val bin = messagesOf(drain(o.rig.session)).single { it.op == Op.DATA }
        assertArrayEquals(PipeRecords.encode(PipeRecords.BINARY, 0, frame), bin.body)
    }

    @Test
    fun thePhonesCloseNeedsItsCloseAckWithinTwoSeconds() {
        // Acknowledged in time: the stream ends LOCAL_CLOSE and a LINK_STATE with the flags follows.
        run {
            val o = open()
            val events = collect(o.console)
            assertTrue(o.rig.session.consoleClose(PipeConsoleClose.NORMAL))
            assertTrue(o.rig.session.tick(10))
            val out = messagesOf(drain(o.rig.session, now = 10))
            assertEquals(listOf(Triple(Op.CLOSE, 1, "0000"), Triple(Op.LINK_STATE, 0, "03000000")), out.map { Triple(it.op, it.id, toHex(it.body)) })
            assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.DATA, 1, byteArrayOf(1), now = 11)) // crossed: discarded
            assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.CLOSE_ACK, 1, now = 2_000))
            assertTrue(o.rig.session.tick(2_010))
            val ended = events.last() as PipeConsole.Event.Ended
            assertEquals(PipeSession.EndHow.LOCAL_CLOSE to 0, ended.how to ended.code)
            assertEquals(0, o.rig.session.consoleId)
        }
        // Not acknowledged: DEADLINE 2 s after the stack took the CLOSE.
        val o = open()
        assertTrue(o.rig.session.consoleClose(PipeConsoleClose.REVOKED))
        drain(o.rig.session, now = 100)
        assertTrue(o.rig.session.tick(2_099))
        assertFalse(o.rig.session.tick(2_100))
        assertEquals(PipeError.DEADLINE, o.rig.session.error)
        // A CLOSE_ACK nobody asked for is a protocol error.
        val p = open()
        assertEquals(PipeSession.Rx.REJECTED, p.rig.device.send(p.rig.session, Op.CLOSE_ACK, 1))
        assertEquals(PipeError.BAD_PROTOCOL, p.rig.session.error)
    }

    @Test
    fun theP4sCloseReasonsAreReportedAndAcked() {
        for (reason in 0..5) {
            val o = open()
            val events = collect(o.console)
            assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.CLOSE, 1, le16(reason)))
            assertEquals(listOf(Op.CLOSE_ACK), messagesOf(drain(o.rig.session)).map { it.op })
            val ended = events.single() as PipeConsole.Event.Ended
            assertEquals(PipeSession.EndHow.PEER_CLOSE to reason, ended.how to ended.code)
            assertEquals(PipeConsole.State.OPENING, o.console.state.value)
        }
        // Firmware 1.0: a reason the phone does not know closes the console with an error (CLOSE_ACK).
        val o = open()
        val unknown = collect(o.console)
        assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.CLOSE, 1, le16(6)))
        assertEquals(listOf(Op.CLOSE_ACK), messagesOf(drain(o.rig.session)).map { it.op })
        val ended = unknown.single() as PipeConsole.Event.Ended
        assertEquals(PipeSession.EndHow.PEER_CLOSE to 6, ended.how to ended.code)
        assertEquals(PipeSession.Rx.REJECTED, open().let { it.rig.device.send(it.rig.session, Op.FIN, 1, le32(0)) })
    }

    @Test
    fun consoleOpensAreRefusedByRule() {
        // Not wanted: 16 and a LINK_STATE; port 2: 17; a second console: 9; a host: protocol error.
        val off = PipeRig(console = PipeConsole(), consoleWanted = false)
        off.hello()
        assertEquals(PipeSession.Rx.ACCEPTED, off.device.send(off.session, Op.OPEN, 1, consoleOpenBody()))
        assertTrue(off.session.tick(1))
        assertEquals(listOf(Triple(Op.OPEN_ERR, 1, "1000"), Triple(Op.LINK_STATE, 0, "01000000")),
            messagesOf(drain(off.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        val o = open()
        assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.OPEN, 2, consoleOpenBody(port = 2)))
        assertEquals(PipeSession.Rx.ACCEPTED, o.rig.device.send(o.rig.session, Op.OPEN, 3, consoleOpenBody()))
        assertEquals(listOf(Triple(Op.OPEN_ERR, 2, "1100"), Triple(Op.OPEN_ERR, 3, "0900")),
            messagesOf(drain(o.rig.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        assertEquals(PipeSession.Rx.REJECTED, o.rig.device.send(o.rig.session, Op.OPEN, 4, openBody(ADDR_LOCAL, byteArrayOf(0x78), 1, 4096)))
    }

    @Test
    fun theRelaySwitchGoesOutAsLinkStateAndRefusesRelayOpens() {
        // A console sink (never wanted here), so the session announces the console capability.
        val rig = PipeRig(console = RecordingConsole())
        rig.hello()
        rig.session.setRelayOn(false)
        assertTrue(rig.session.tick(10))
        assertEquals(listOf(Triple(Op.LINK_STATE, 0, "00000000")), messagesOf(drain(rig.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.OPEN, 1, openBody(ADDR_IPV4, TEST_IPV4, 443), now = 20))
        assertTrue("admission never ran", rig.admitted.isEmpty())
        // The 16 forces a LINK_STATE with the current flags, at most one per second.
        assertTrue(rig.session.tick(500))
        assertEquals(listOf(Triple(Op.OPEN_ERR, 1, "1000")), messagesOf(drain(rig.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        assertTrue(rig.session.tick(1_010))
        assertEquals(listOf(Triple(Op.LINK_STATE, 0, "00000000")), messagesOf(drain(rig.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        // On again: the link never went down.
        rig.session.setRelayOn(true)
        assertTrue(rig.session.tick(2_020))
        assertEquals(listOf(Triple(Op.LINK_STATE, 0, "01000000")), messagesOf(drain(rig.session)).map { Triple(it.op, it.id, toHex(it.body)) })
        assertEquals(PipeSession.State.READY, rig.session.state)
        // The P4's own LINK_STATE (console offer withdrawn) is a snapshot; unknown bits are ignored,
        // a must-understand one (0xC0) fails the session.
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.LINK_STATE, 0, le32(1)))
        assertTrue(rig.session.consoleOffered)
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.LINK_STATE, 0, le32(0)))
        assertFalse(rig.session.consoleOffered)
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.LINK_STATE, 0, le32(2)))
        assertFalse(rig.session.consoleOffered)
        assertEquals(PipeSession.Rx.REJECTED, rig.device.send(rig.session, Op.LINK_STATE, 0, le32(0x80)))
        assertEquals(PipeError.MUST_UNDERSTAND, rig.session.error)
    }

    @Test
    fun endSessionSendsReset18AfterWhatIsQueuedAndSilenceFailsTheSession() {
        val rig = PipeRig()
        rig.hello()
        assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.PING, 0, hex("01020304")))
        assertTrue(rig.session.endSession())
        assertEquals(PipeSession.State.ENDING, rig.session.state)
        assertEquals(listOf(Op.PONG, Op.RESET), messagesOf(drain(rig.session)).map { it.op })
        assertEquals(PipeSession.EndKind.LOCAL_RESET, rig.session.endKind)
        assertEquals(PipeError.PAUSED, rig.session.error)
        val quiet = PipeRig()
        quiet.hello()
        assertTrue(quiet.session.tick(PipeWire.SILENCE_MS))
        assertFalse(quiet.session.tick(PipeWire.SILENCE_MS + 1))
        assertEquals(PipeError.DEADLINE, quiet.session.error)
    }

    // ---- through the engine -------------------------------------------------------------------

    @Test
    fun theEngineCarriesTheConsoleAndTheSwitches() {
        val console = PipeConsole().apply { setWanted(true) }
        val events = collect(console)
        val r = SecureRig(console = console).also { rigs += it }
        r.ready(p4Flags = PipeWire.P4_CONSOLE_OFFERED)
        val ack = r.sync().single { it.op == Op.HELLO_ACK }
        assertEquals(PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED, ack.body[17].toInt())
        Poll.until("console opening") { console.state.value == PipeConsole.State.OPENING }
        assertTrue(r.engine.currentStats.consoleOffered)

        r.send(Op.OPEN, 1, consoleOpenBody())
        val ok = r.await("console OPEN_OK") { it.op == Op.OPEN_OK && it.id == 1 }
        assertEquals(4096L, u32(ok.body, 0))
        Poll.until("console open") { console.state.value == PipeConsole.State.OPEN }
        r.send(Op.DATA, 1, record(PipeRecords.INFO, info.toByteArray()))
        Poll.until("INFO") { console.info.value != null }
        assertEquals(PipeConsole.Send.QUEUED, console.sendCommand("status"))
        val cmd = r.await("COMMAND") { it.op == Op.DATA && it.id == 1 }
        assertEquals("81000600" + toHex("status".toByteArray()), toHex(cmd.body))
        assertTrue(r.engine.currentStats.consoleOpen)
        assertEquals("the console is not a relay stream", 0, r.engine.currentStats.liveStreams)

        // Relay off: LINK_STATE 2, the link stays up, a relay OPEN gets 16.
        r.engine.setRelayOn(false)
        val off = r.await("LINK_STATE relay off") { it.op == Op.LINK_STATE }
        assertEquals(PipeWire.PHONE_CONSOLE_WANTED.toLong(), u32(off.body, 0))
        r.open(2, 443)
        val refused = r.await("OPEN_ERR 16") { it.op == Op.OPEN_ERR && it.id == 2 }
        assertEquals(PipeError.SERVICE_OFF.code, u16(refused.body, 0))
        assertEquals("ready", r.engine.currentStats.stage)

        // Console not wanted any more: CONSOLE_WANTED falls; the P4 closes with 4 and is acked.
        console.setWanted(false)
        r.await("LINK_STATE 0", timeoutMs = 3_000) { it.op == Op.LINK_STATE && u32(it.body, 0) == 0L }
        r.send(Op.CLOSE, 1, le16(PipeConsoleClose.NOT_WANTED))
        r.await("CLOSE_ACK") { it.op == Op.CLOSE_ACK && it.id == 1 }
        Poll.until("console off") { console.state.value == PipeConsole.State.OFF }
        Poll.until("ended event") { events.any { it is PipeConsole.Event.Ended } }

        // Stop: RESET 18 (PAUSED).
        r.engine.cancel()
        val end = r.awaitEnd()
        assertEquals(PipeError.PAUSED, end.end.error)
        assertTrue(r.sync().any { it.op == Op.RESET && it.id == 0 && u16(it.body, 0) == PipeError.PAUSED.code })
    }
}
