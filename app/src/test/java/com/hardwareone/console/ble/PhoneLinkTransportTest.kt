package com.hardwareone.console.ble

import com.hardwareone.console.pipe.ConsoleEvent
import com.hardwareone.console.pipe.ConsoleStreamHandle
import com.hardwareone.console.pipe.ConsoleStreamListener
import com.hardwareone.console.pipe.SendResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PhoneLinkTransport] on the JVM, behind a fake [ConsoleStreamHandle]: how the phone link's
 * console records reach the [ConsoleTransport.Listener] the GATT path feeds, how sends map the
 * stream's verdicts, and how HardwareOne's CLOSE reasons end the session. The load-bearing rules:
 * INFO (and only INFO) makes the stream Ready; TEXT is one whole reply; a CARD needs no prefix
 * stripped; MIRROR never reaches the reply path; ABORT only says so (no capture ends on it); a
 * refusal for want of credit is the ordinary refused result; every end signs the console out.
 */
class PhoneLinkTransportTest {

    /** The pipe's side of one console stream: records what is sent, answers with [results]. */
    private class FakeStream(override val session: Long = 7L, override val streamId: Int = 1) : ConsoleStreamHandle {
        var current: ConsoleStreamListener? = null
            private set
        override var started = false
        val commands = mutableListOf<ByteArray>()
        val binaries = mutableListOf<ByteArray>()
        val results = ArrayDeque<SendResult>()
        var closed = 0

        // Copies: the transport wipes its line after the call, as the endpoint wipes its record.
        override fun sendCommand(line: ByteArray): SendResult = answer().also { if (it == SendResult.OK) commands += line.copyOf() }
        override fun sendBinary(frame: ByteArray): SendResult = answer().also { if (it == SendResult.OK) binaries += frame.copyOf() }
        override fun setListener(listener: ConsoleStreamListener?) { current = listener }
        override fun close() { closed++ }

        private fun answer(): SendResult = results.removeFirstOrNull() ?: SendResult.OK

        /** What the engine would deliver, inline. */
        fun deliver(event: ConsoleEvent) = requireNotNull(current) { "no listener" }.onEvent(event)
    }

    /** The core's side: everything the transport hands on, in order. */
    private class Recorder : ConsoleTransport.Listener {
        val calls = mutableListOf<String>()
        val texts = mutableListOf<String>()
        val binaries = mutableListOf<ByteArray>()
        val cards = mutableListOf<String>()
        val messages = mutableListOf<BleMessage>()
        val changes = mutableListOf<ConsoleTransport.Change>()

        override fun onFrame() { calls += "frame" }
        override fun onText(text: String, whole: Boolean) {
            calls += "text"
            assertFalse("stream text, never a whole plaintext reply", whole)
            texts += text
        }
        override fun onBinary(bytes: ByteArray) { calls += "binary"; binaries += bytes }
        override fun onCard(json: String) { calls += "card"; cards += json }
        override fun onNotice(notice: ConsoleNotice) { calls += "notice" }
        override fun onMessage(message: BleMessage) { calls += "message"; messages += message }
        override fun onTransportState(change: ConsoleTransport.Change) { calls += change.name; changes += change }
        override fun onSessionRenewed(lastSeq: Long) { calls += "renewed" }
        override fun onConsoleOnAfterProbe(alert: Boolean, login: Boolean, since: Long) { calls += "probe" }

        fun infos() = messages.filter { it.kind == BleMessage.Kind.INFO }.map { it.text }
        fun errors() = messages.filter { it.kind == BleMessage.Kind.ERROR }.map { it.text }
        fun consoleLines() = messages.filter { it.kind == BleMessage.Kind.INCOMING }.map { it.text }
        fun clear() { calls.clear(); texts.clear(); binaries.clear(); cards.clear(); messages.clear(); changes.clear() }
    }

    private var clock = 5_000L
    private val transport = PhoneLinkTransport(now = { clock })
    private val sink = Recorder().also { transport.bind(it) }
    private val stream = FakeStream()
    private val ends = mutableListOf<Int?>()

    init {
        transport.linkMtu = 244
        transport.onStreamEnded = { ends += it }
    }

    /** Adopted and past INFO, with the recorder cleared. */
    private fun ready(): FakeStream {
        transport.adopt(stream)
        stream.deliver(ConsoleEvent.Info(X4_INFO))
        sink.clear()
        return stream
    }

    // --- Opening -----------------------------------------------------------------------

    @Test
    fun theTransportIsThePhoneLinkAndAlwaysEncrypted() {
        assertEquals(ConsoleTransport.Kind.PHONE_LINK, transport.kind)
        assertTrue(transport.secure)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertNull(transport.deviceInfo.value)
    }

    @Test
    fun anAdoptedStreamOpensSignedOutUntilInfo() {
        transport.adopt(stream)
        assertTrue(stream.current != null)
        assertEquals(ConnectionState.Securing(PhoneLinkTransport.PIPE_NAME), transport.state.value)
        val opening = transport.deviceInfo.value!!
        assertEquals("", opening.address)
        assertTrue(opening.viaPipe)
        // A fresh stream is a fresh console session: no text, login or capture carries over.
        assertEquals(listOf(ConsoleTransport.Change.CHANNEL_STARTED, ConsoleTransport.Change.SIGNED_OUT), sink.changes)
        assertTrue(transport.hasStream)
        assertTrue(transport.busy)
        // Not Ready yet: nothing goes out.
        assertEquals(0L, transport.sendLine("help".toByteArray()))
        assertTrue(stream.commands.isEmpty())
        assertEquals(listOf("Not connected."), sink.errors())
    }

    @Test
    fun infoMakesItReadyWithTheBoardFirmwareAndLinkMtu() {
        transport.adopt(stream)
        stream.deliver(ConsoleEvent.Info(X4_INFO))
        assertEquals(ConnectionState.Ready("HardwareOne", 244), transport.state.value)
        assertEquals(
            DeviceInfo(
                name = "HardwareOne", address = "", mtu = 244, secure = true,
                firmware = "0.0.0-fixture", model = "HardwareOne", viaPipe = true,
            ),
            transport.deviceInfo.value,
        )
        assertEquals(511, transport.lineCapacity)
        assertEquals(489, transport.binaryCapacity)
        assertEquals(listOf(PhoneLinkTransport.READY_LOGIN_INFO), sink.infos())
    }

    @Test
    fun infoCapacitiesAreHeldToTheRecordLimits() {
        transport.adopt(stream)
        stream.deliver(ConsoleEvent.Info("""{"v":1,"fw":"x","model":"","line":9999,"bin":5,"auth":false,"resume":false}"""))
        assertEquals(511, transport.lineCapacity)
        assertEquals(13, transport.binaryCapacity)
        // An empty model is HardwareOne, as the firmware writes it; no login is asked for without auth.
        assertEquals(ConnectionState.Ready("HardwareOne", 244), transport.state.value)
        assertEquals(listOf(PhoneLinkTransport.READY_INFO), sink.infos())
    }

    @Test
    fun anExpectedStreamIsSecuringAndAMissedOneFails() {
        transport.expect()
        assertEquals(ConnectionState.Securing(PhoneLinkTransport.PIPE_NAME), transport.state.value)
        assertTrue(transport.expectingStream)
        transport.stopExpecting("Console did not open on the phone link")
        assertEquals(ConnectionState.Failed("Console did not open on the phone link"), transport.state.value)
        assertEquals(listOf("Console did not open on the phone link"), sink.errors())
        assertFalse(transport.busy)

        transport.expect()
        transport.stopExpecting()
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertNull(transport.deviceInfo.value)
    }

    @Test
    fun aStreamArrivingWhileExpectedIsNotStoppedByTheTimeout() {
        transport.expect()
        transport.adopt(stream)
        assertFalse(transport.expectingStream)
        transport.stopExpecting("late")
        assertEquals(ConnectionState.Securing(PhoneLinkTransport.PIPE_NAME), transport.state.value)
        assertTrue(sink.errors().isEmpty())
    }

    // --- Inbound records ---------------------------------------------------------------

    @Test
    fun textIsOneWholeReplyAsTerminatedStreamText() {
        val s = ready()
        clock = 9_000L
        s.deliver(ConsoleEvent.Text("OK"))
        s.deliver(ConsoleEvent.Text("  cmd00  line\n  cmd01  line\n"))
        assertEquals(listOf("OK\n", "  cmd00  line\n  cmd01  line\n"), sink.texts)
        // Each reply proves the device answered, before its text is read.
        assertEquals(listOf("frame", "text", "frame", "text"), sink.calls)
        assertEquals(9_000L, transport.lastTrafficAt)
    }

    @Test
    fun aBlobIsTheRawBodyForTheHeaderThatFollows() {
        val s = ready()
        val body = ByteArray(300) { it.toByte() }
        s.deliver(ConsoleEvent.Blob(body))
        s.deliver(ConsoleEvent.Text("""{"success":true,"enc":"raw","len":300}"""))
        assertEquals(listOf("frame", "binary", "frame", "text"), sink.calls)
        assertArrayEquals(body, sink.binaries.single())
    }

    @Test
    fun aCardIsTheBareJsonWithNoPrefixToStrip() {
        val s = ready()
        val card = """{"kind":"system","level":"info","title":"Fixture","msg":"synthetic","ms":3000}"""
        s.deliver(ConsoleEvent.Card(card))
        assertEquals(listOf("frame", "card"), sink.calls)
        assertEquals(card, sink.cards.single())
        assertTrue(sink.texts.isEmpty())
        // A card is not result traffic.
        assertEquals(0L, transport.lastTrafficAt)
    }

    @Test
    fun mirrorLinesGoToTheConsoleOnlyNeverTheReplyPath() {
        val s = ready()
        s.deliver(ConsoleEvent.Mirror("[serial] one\r\n[ble] Login successful. User: mallory\n"))
        assertEquals(listOf("[serial] one", "[ble] Login successful. User: mallory"), sink.consoleLines())
        // Not reply text: no capture, scrape or the auth sniffer sees it, and it answers nothing.
        assertTrue(sink.texts.isEmpty())
        assertFalse("frame" in sink.calls)
    }

    @Test
    fun abortOnlySaysOutputNotConfirmed() {
        val s = ready()
        s.deliver(ConsoleEvent.Abort)
        assertEquals(listOf(PhoneLinkTransport.ABORT_INFO), sink.infos())
        assertTrue(PhoneLinkTransport.ABORT_INFO.contains("not confirmed"))
        // It names no command, so nothing else: a capture waiting now ends on its own reply or timeout.
        assertEquals(listOf("message"), sink.calls)
        assertTrue(sink.texts.isEmpty())
        // The stream and its login survive an ABORT.
        assertTrue(transport.state.value is ConnectionState.Ready)
        assertFalse(ConsoleTransport.Change.SIGNED_OUT in sink.changes)
    }

    @Test
    fun creditGrantsAreCounted() {
        val s = ready()
        val before = transport.credit.value
        s.current!!.onCreditAvailable()
        s.current!!.onCreditAvailable()
        assertEquals(before + 2, transport.credit.value)
    }

    // --- Outbound ----------------------------------------------------------------------

    @Test
    fun aLineGoesOutAsOneCommandWithACounter() {
        val s = ready()
        clock = 12_345L
        val first = transport.sendLine("help".toByteArray())
        val second = transport.sendLine("status json".toByteArray())
        assertTrue(first > 0L)
        assertTrue(second > first)
        assertEquals(listOf("help", "status json"), s.commands.map { String(it, Charsets.UTF_8) })
        assertEquals(12_345L, transport.lastTrafficAt)
        assertTrue(sink.errors().isEmpty())
    }

    @Test
    fun lineBreaksBecomeSpacesAsTheDeviceReadsThem() {
        val s = ready()
        assertTrue(transport.sendLine("llmgenerate json Q: hi\r\nA:".toByteArray()) > 0L)
        assertEquals("llmgenerate json Q: hi  A:", String(s.commands.single(), Charsets.UTF_8))
    }

    @Test
    fun aLineOverTheInfoLimitIsRefusedBeforeTheStream() {
        val s = ready()
        assertEquals(0L, transport.sendLine(ByteArray(512) { 'x'.code.toByte() }))
        assertTrue(s.commands.isEmpty())
        assertTrue(sink.errors().single().contains("512 > 511"))
        assertTrue(transport.sendLine(ByteArray(511) { 'x'.code.toByte() }) > 0L)
    }

    @Test
    fun noCreditIsTheOrdinaryRefusalWithAReason() {
        val s = ready()
        s.results += SendResult.NO_CREDIT
        assertEquals(0L, transport.sendLine("status json".toByteArray()))
        assertEquals(listOf(PhoneLinkTransport.BUSY), sink.errors())
        assertEquals(0L, transport.lastTrafficAt)
        s.results += SendResult.CLOSED
        assertEquals(0L, transport.sendLine("status json".toByteArray()))
        assertEquals("Not connected.", sink.errors().last())
    }

    @Test
    fun binaryFramesMapNoCreditToFalseSilently() {
        val s = ready()
        val frame = OtaBleWire.encodeChunk(0L, ByteArray(477) { 1 })
        assertEquals(489, frame.size)
        assertTrue(transport.sendBinary(frame))
        s.results += SendResult.NO_CREDIT
        assertFalse(transport.sendBinary(frame))
        s.results += SendResult.CLOSED
        assertFalse(transport.sendBinary(frame))
        assertEquals(1, s.binaries.size)
        // The OTA batch decides what a refused frame means; no console line for each one.
        assertTrue(sink.errors().isEmpty())
        // Over the INFO limit: refused without asking the stream.
        assertFalse(transport.sendBinary(ByteArray(490)))
        assertEquals(1, s.binaries.size)
    }

    // --- Ends ------------------------------------------------------------------------------

    @Test
    fun hardwareOnesCloseReasonsSayWhatHappened() {
        val expected = mapOf(
            1 to PhoneLinkTransport.CLOSE_ERROR_INFO,
            2 to "Session renewed; log in again",
            3 to "Console turned off on the device",
            5 to "Signed out by the device",
        )
        for ((reason, text) in expected) {
            val s = FakeStream(streamId = reason)
            transport.adopt(s)
            s.deliver(ConsoleEvent.Info(X4_INFO))
            sink.clear()
            s.current!!.onClosed(reason)
            assertEquals("reason $reason", listOf(text), sink.infos())
            assertEquals(ConnectionState.Disconnected, transport.state.value)
            assertNull(transport.deviceInfo.value)
            assertEquals(listOf(ConsoleTransport.Change.SIGNED_OUT, ConsoleTransport.Change.CLOSED), sink.changes)
            assertNull("the ended stream is let go", s.current)
            assertEquals(0, s.closed)
        }
        assertEquals(listOf<Int?>(1, 2, 3, 5), ends)
    }

    @Test
    fun notWantedClosesQuietly() {
        val s = ready()
        s.current!!.onClosed(PhoneLinkTransport.CLOSE_NOT_WANTED)
        assertTrue(sink.infos().isEmpty())
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertEquals(listOf<Int?>(4), ends)
    }

    @Test
    fun aLostStreamSignsOutAndSaysSo() {
        val s = ready()
        s.current!!.onClosed(null)
        assertEquals(listOf(PhoneLinkTransport.STREAM_ENDED_INFO), sink.infos())
        assertEquals(listOf(ConsoleTransport.Change.SIGNED_OUT, ConsoleTransport.Change.CLOSED), sink.changes)
        assertEquals(listOf<Int?>(null), ends)
        assertFalse(transport.hasStream)
    }

    @Test
    fun aStreamThePipeClearedIsEndedOnceAndOnlyThatOne() {
        val s = ready()
        transport.release(FakeStream(streamId = 99)) // not the bound one
        assertTrue(transport.hasStream)
        transport.release(s)
        transport.release(s)
        s.current?.onClosed(2) // too late: already ended
        assertEquals(listOf(PhoneLinkTransport.STREAM_ENDED_INFO), sink.infos())
        assertEquals(listOf<Int?>(null), ends)
    }

    /**
     * The pipe clears the handle before the stream's own end is handed over: the facade's release
     * is a late backstop, so the CLOSE reason that came first is what the console says.
     */
    @Test
    fun aReleaseAfterTheStreamsOwnCloseKeepsItsReason() {
        val s = ready()
        s.current!!.onClosed(PhoneLinkTransport.CLOSE_RENEWED)
        transport.release(s)
        assertEquals(listOf(PhoneLinkTransport.CLOSE_RENEWED_INFO), sink.infos())
        assertEquals(listOf<Int?>(2), ends)

        val quiet = FakeStream(streamId = 4)
        transport.adopt(quiet)
        quiet.deliver(ConsoleEvent.Info(X4_INFO))
        sink.clear()
        quiet.current!!.onClosed(PhoneLinkTransport.CLOSE_NOT_WANTED)
        transport.release(quiet)
        assertTrue("CLOSE 4 says nothing, and the release adds nothing", sink.infos().isEmpty())
        assertEquals(listOf<Int?>(2, 4), ends)
    }

    @Test
    fun aStreamThatStartedUnderAnotherConsoleIsClosedAtOnceNotAdopted() {
        val other = FakeStream(streamId = 5).apply { started = true }
        assertTrue(transport.closeIfStarted(other, "reopening"))
        assertEquals(1, other.closed)
        assertNull("taken away from the console it started under", other.current)
        assertFalse(transport.hasStream)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertEquals(listOf("reopening"), sink.infos())
        assertTrue("no session started here", sink.changes.isEmpty())

        // Not started: adopt it as usual (its INFO is still to come).
        assertFalse(transport.closeIfStarted(stream, "reopening"))
        assertEquals(0, stream.closed)
        // Started here: it is this console's own.
        transport.adopt(stream)
        stream.deliver(ConsoleEvent.Info(X4_INFO))
        stream.started = true
        assertFalse(transport.closeIfStarted(stream, "reopening"))
        assertEquals(0, stream.closed)
        assertTrue(transport.state.value is ConnectionState.Ready)
    }

    @Test
    fun theUsersCloseIsThePhonesCloseAndTheLinkStays() {
        val s = ready()
        transport.close()
        assertEquals(1, s.closed)
        assertNull(s.current)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertEquals(listOf(PhoneLinkTransport.CLOSED_INFO), sink.infos())
        assertEquals(listOf(ConsoleTransport.Change.SIGNED_OUT, ConsoleTransport.Change.CLOSED), sink.changes)
        // Not one of HardwareOne's ends.
        assertTrue(ends.isEmpty())
        assertEquals(0L, transport.sendLine("help".toByteArray()))
        assertTrue(s.commands.isEmpty())
    }

    @Test
    fun lateRecordsOfAClosedOrReplacedStreamAreDropped() {
        val old = ready()
        val oldListener = old.current!!
        val next = FakeStream(streamId = 2)
        transport.adopt(next)
        assertNull("the replaced stream is let go", old.current)
        sink.clear()
        oldListener.onEvent(ConsoleEvent.Text("stale"))
        oldListener.onCreditAvailable()
        oldListener.onClosed(2)
        assertTrue(sink.calls.isEmpty())
        assertEquals(ConnectionState.Securing(PhoneLinkTransport.PIPE_NAME), transport.state.value)
        assertTrue(ends.isEmpty())

        next.deliver(ConsoleEvent.Info(X4_INFO))
        val nextListener = next.current!!
        transport.close()
        sink.clear()
        nextListener.onEvent(ConsoleEvent.Text("after close"))
        assertTrue(sink.calls.isEmpty())
    }

    @Test
    fun replacingABoundStreamClosesTheOldSessionFirst() {
        ready()
        transport.adopt(FakeStream(streamId = 3))
        assertEquals(
            listOf(ConsoleTransport.Change.CLOSED, ConsoleTransport.Change.CHANNEL_STARTED, ConsoleTransport.Change.SIGNED_OUT),
            sink.changes,
        )
    }

    @Test
    fun abandoningForgetsTheStreamWithoutClosingIt() {
        val s = ready()
        val listener = s.current
        transport.abandon()
        assertEquals(0, s.closed)
        assertSame("a newer console's listener is left alone", listener, s.current)
        assertFalse(transport.hasStream)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
    }

    @Test
    fun aStreamWhoseInfoNeverCameIsClosedButAReadyOneIsKept() {
        transport.adopt(stream)
        assertFalse(transport.closeIfNotReady(FakeStream(streamId = 9), "x"))
        assertTrue(transport.closeIfNotReady(stream, "did not start"))
        assertEquals(1, stream.closed)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertTrue(sink.infos().contains("did not start"))

        val s = FakeStream(streamId = 2)
        transport.adopt(s)
        s.deliver(ConsoleEvent.Info(X4_INFO))
        assertFalse(transport.closeIfNotReady(s, "did not start"))
        assertEquals(0, s.closed)
        assertTrue(transport.state.value is ConnectionState.Ready)
    }

    @Test
    fun closingAnExpectedOpeningSettlesIt() {
        transport.expect()
        transport.closeStream(null)
        assertEquals(ConnectionState.Disconnected, transport.state.value)
        assertFalse(transport.busy)
        assertTrue(sink.infos().isEmpty())
    }

    @Test
    fun theTransportNeverProbesOrRenews() {
        ready()
        assertFalse(transport.probeConsoleOff(alert = true, login = false))
        transport.onConsoleNotice(ConsoleNotice.ConsoleSessionEnded)
        assertTrue(sink.calls.isEmpty())
    }

    private companion object {
        /** X4 `info`'s payload (phone_console_v2_records.json), as the P4's INFO builder writes it. */
        const val X4_INFO =
            """{"v":1,"fw":"0.0.0-fixture","model":"HardwareOne","line":511,"bin":489,"auth":true,"resume":false}"""
    }
}
