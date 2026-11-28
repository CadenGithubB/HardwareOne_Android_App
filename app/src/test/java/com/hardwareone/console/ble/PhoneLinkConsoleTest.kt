package com.hardwareone.console.ble

import com.hardwareone.console.pipe.Op
import com.hardwareone.console.pipe.PipeConsole
import com.hardwareone.console.pipe.PipeConsoleClose
import com.hardwareone.console.pipe.PipeRecords
import com.hardwareone.console.pipe.PipeRig
import com.hardwareone.console.pipe.PipeSession
import com.hardwareone.console.pipe.consoleOpenBody
import com.hardwareone.console.pipe.drain
import com.hardwareone.console.pipe.le16
import com.hardwareone.console.pipe.le32
import com.hardwareone.console.pipe.messagesOf
import com.hardwareone.console.pipe.parseRecords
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
 * The console logic ([ConsoleCore]) on the phone link's console stream ([PhoneLinkConsole]) with a
 * real [PipeConsole] on a [PipeSession] whose device end the test plays (as in PipeConsoleTest):
 * framed replies (`@<id> ok|err|out`, BLE_ConsoleReply.h) reach their requests and the console,
 * refusals with their codes, cards, mirror output, `fileread … bin` bodies as BLOB chains,
 * ABORT, the stream's end and renewal, OTA frames paced by the device's credit, and the command
 * length limit with the request prefix. Record bytes follow BLE_PhonePipeConsoleCore.h.
 */
class PhoneLinkConsoleTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())

    @After
    fun tearDown() = scope.cancel()

    /** A manual clock for [ConsoleCore.Timers]: tasks run in due order when time advances. */
    private class FakeTimers : ConsoleCore.Timers {
        var now = 0L
        private var seq = 0L
        private val tasks = ArrayList<Triple<Long, Long, Runnable>>()
        override fun post(r: Runnable) = postDelayed(r, 0)
        override fun postDelayed(r: Runnable, delayMs: Long) { tasks += Triple(now + delayMs, seq++, r) }
        override fun remove(r: Runnable) { tasks.removeAll { it.third === r } }
        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = tasks.filter { it.first <= end }.minWithOrNull(compareBy({ it.first }, { it.second })) ?: break
                tasks.remove(next)
                now = next.first
                next.third.run()
            }
            now = end
        }
    }

    private val info = """{"v":1,"fw":"1.0.0","model":"HardwareOne","line":511,"bin":489,"auth":true,"resume":false}"""

    private fun record(type: Int, payload: ByteArray, more: Boolean = false) =
        PipeRecords.encode(type, if (more) PipeRecords.MORE else 0, payload)

    private fun text(s: String) = record(PipeRecords.TEXT, s.toByteArray())

    private inner class Rig(infoJson: String = info) {
        val timers = FakeTimers()
        val console = PipeConsole()
        val pipe = PipeRig(console = console, consoleWanted = true)
        lateinit var link: PhoneLinkConsole
        val core = ConsoleCore(timers, object : ConsoleCore.Link {
            override val ready: Boolean get() = link.open
            override fun write(command: String): Boolean = link.write(command)
            override fun silenceHint(): String = ""
            override val lineCapacity: Int get() = link.commandCapacity
        }, clock = { timers.now })
        var changes = 0
        val captures = sync<Capture>()
        val incoming = sync<String>()
        val cards = sync<DeviceNotification>()
        val messages = sync<BleMessage>()

        init {
            scope.launch { core.captures.collect { captures += it } }
            scope.launch { core.incoming.collect { incoming += it } }
            scope.launch { core.notifications.collect { cards += it } }
            scope.launch { core.messages.collect { messages += it } }
            link = PhoneLinkConsole(console, core, timers, scope) { changes++ }
            // The engine's part: queued records move into the session when kicked.
            console.bind(object : PipeConsole.Link {
                override fun consoleWanted(wanted: Boolean) = Unit
                override fun consoleKick() = console.drainTo(pipe.session)
                override fun consoleClose(reason: Int): Boolean = pipe.session.consoleClose(reason)
            })
            link.attach()
            pipe.hello()
            console.linkState(ready = true, offered = true)
            openStream(1, infoJson)
        }

        fun openStream(id: Int, infoJson: String = info) {
            assertEquals(PipeSession.Rx.ACCEPTED, pipe.device.send(pipe.session, Op.OPEN, id, consoleOpenBody()))
            drain(pipe.session)
            p4(id, record(PipeRecords.INFO, infoJson.toByteArray()))
        }

        /** The device's records on stream [id]; returns the records the phone sent meanwhile. */
        fun p4(id: Int = 1, bytes: ByteArray): List<Triple<Int, Int, ByteArray>> {
            for (chunk in bytes.toList().chunked(400)) {
                assertEquals(PipeSession.Rx.ACCEPTED, pipe.device.send(pipe.session, Op.DATA, id, chunk.toByteArray()))
            }
            return sent()
        }

        /** Everything the phone has ready, as console records. */
        fun sent(): List<Triple<Int, Int, ByteArray>> {
            val data = messagesOf(drain(pipe.session)).filter { it.op == Op.DATA }
            return parseRecords(data.fold(ByteArray(0)) { a, m -> a + m.body })
        }

        fun commands(records: List<Triple<Int, Int, ByteArray>>) =
            records.filter { it.first == PipeRecords.COMMAND }.map { String(it.third) }
    }

    private fun <T> sync(): MutableList<T> = java.util.Collections.synchronizedList(ArrayList())

    /** A framed reply as the device sends it on this stream: one TEXT chain. */
    private fun reply(id: String, kind: String, body: String) =
        text("@$id $kind ${body.toByteArray().size}\n$body")

    /** The id a COMMAND record went out under, and its command line. */
    private fun split(line: String) = line.substring(1, line.indexOf(' ')) to line.substringAfter(' ')

    @Test
    fun replyLinesReachTheCaptureAndTheConsole() {
        val r = Rig()
        assertTrue(r.link.open)
        assertEquals(PipeConsole.State.OPEN, r.console.state.value)
        r.core.sendCommand("login admin pw")
        val (loginId, loginLine) = split(r.commands(r.sent()).single())
        assertEquals("login admin pw", loginLine)
        r.p4(bytes = reply(loginId, "ok", "[ble] Login successful. User: admin (admin)"))
        assertTrue(r.core.authenticated.value)
        assertEquals("admin", r.core.sessionRole.value)
        r.core.sendCaptured("status json", "status")
        val (id, line) = split(r.commands(r.sent()).single())
        assertEquals("status json", line)
        // An unframed line while the capture waits is not its reply: it reaches the console.
        r.p4(bytes = text("""{"stray":true}"""))
        r.p4(bytes = reply(id, "ok", """{"uptime":12,"heap":{"free":1}}"""))
        r.timers.advance(0)
        val c = r.captures.single()
        assertEquals("status" to """{"uptime":12,"heap":{"free":1}}""", c.tag to c.text)
        assertFalse(c.timedOut)
        // Each TEXT message is a whole message; its lines reach the console one by one, without the header.
        r.core.sendCommand("help")
        val (helpId, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = reply(helpId, "out", "alpha\r\nbeta\n") + reply(helpId, "ok", "gamma"))
        assertEquals(
            listOf("[ble] Login successful. User: admin (admin)", """{"stray":true}""", "alpha", "beta", "gamma"),
            r.incoming.toList(),
        )
        assertTrue("records and payload bytes are counted", r.core.traffic.value.txBytes > 0 && r.core.traffic.value.rxBytes > 0)
    }

    @Test
    fun aRefusalEndsTheCaptureWithItsReasonAndCode() {
        val r = Rig()
        r.core.sendCaptured("sensors json", "sensors")
        val (id, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = reply(id, "err unknown_command", "Unknown command: sensors\nType 'help' for available commands"))
        r.timers.advance(0)
        val c = r.captures.single()
        assertEquals("sensors", c.tag)
        assertEquals("Unknown command: sensors", c.failure)
        assertEquals("unknown_command", c.code)
        assertTrue(r.incoming.isEmpty())
        // A session refusal ends it at once and moves the sign-in state.
        r.core.sendCaptured("status json", "status")
        val (id2, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = reply(id2, "err auth_required", "Authentication required. Use: login <username> <password>"))
        r.timers.advance(0)
        assertEquals("Authentication required. Use: login <username> <password>", r.captures.last().failure)
        assertFalse(r.core.authenticated.value)
    }

    @Test
    fun cardsBecomeNotificationsAndNeverReachTheCapture() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        val (id, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = record(PipeRecords.CARD, """{"kind":"wifi","level":"warning","title":"Wi-Fi","msg":"[ble] Login successful","ms":4000}""".toByteArray()))
        val card = r.cards.single()
        assertEquals("wifi" to "Wi-Fi", card.kind to card.title)
        assertEquals(DeviceNotification.Level.WARNING, card.level)
        assertFalse("a card's text never flips the sign-in", r.core.authenticated.value)
        // An unreadable card reaches the console as the line the direct link would show.
        r.p4(bytes = record(PipeRecords.CARD, """{"title":"x"}""".toByteArray()))
        assertEquals(listOf("""#NOTIF {"title":"x"}"""), r.incoming.toList())
        assertTrue(r.captures.isEmpty())
        r.p4(bytes = reply(id, "ok", """{"ok":true}"""))
        r.timers.advance(0)
        assertEquals("""{"ok":true}""", r.captures.single().text)
    }

    @Test
    fun mirrorOutputGoesToTheConsoleOnly() {
        val r = Rig()
        r.core.sendCaptured("status json", "status")
        val (id, _) = split(r.commands(r.sent()).single())
        // Broadcast output: never a request's reply (even when it looks framed), never the sign-in.
        r.p4(bytes = record(PipeRecords.MIRROR, "@$id ok 2\n{}\n[ble] Login succ".toByteArray()))
        r.p4(bytes = record(PipeRecords.MIRROR, "essful. User: eve (admin)\nhalf".toByteArray()))
        assertEquals(listOf("@$id ok 2", "{}", "[ble] Login successful. User: eve (admin)"), r.incoming.toList())
        assertFalse(r.core.authenticated.value)
        assertTrue(r.captures.isEmpty())
        r.timers.advance(300) // a trailing partial line is flushed when the mirror goes quiet
        assertEquals("half", r.incoming.last())
        r.p4(bytes = reply(id, "ok", """{"ok":1}"""))
        r.timers.advance(0)
        assertEquals("""{"ok":1}""", r.captures.single { !it.timedOut }.text)
    }

    @Test
    fun aBlobChainCarriesTheBinaryReadOfItsRequest() {
        val r = Rig()
        val body = ByteArray(2048) { (it * 7).toByte() }
        r.core.sendCaptured("fileread \"/maps/a.hwmap\" 0 2048 bin", "map")
        val (id, _) = split(r.commands(r.sent()).single())
        val header = """{"success":true,"path":"/maps/a.hwmap","size":5000,"offset":0,"len":2048,"eof":false,"enc":"raw"}"""
        // The body first: a BLOB chain (records of at most 1024 B, MORE on all but the last) that
        // starts with its header line, then the framed JSON reply as TEXT.
        val blob = "@$id out ${body.size}\n".toByteArray() + body
        r.p4(bytes = record(PipeRecords.BLOB, blob.copyOf(1024), more = true) +
            record(PipeRecords.BLOB, blob.copyOfRange(1024, 2048), more = true) +
            record(PipeRecords.BLOB, blob.copyOfRange(2048, blob.size)) + reply(id, "ok", header))
        r.timers.advance(0)
        val c = r.captures.single()
        assertEquals(header, c.text)
        val chunk = FileReadChunk.parse(c.text)!!
        assertEquals("raw" to 2048, chunk.enc to chunk.len)
        assertArrayEquals(body, c.binary)
        assertTrue("opaque bytes never reach the console", r.incoming.isEmpty())
        // A BLOB nobody asked for is dropped, never decoded.
        r.p4(bytes = record(PipeRecords.BLOB, "@77 out 3\n".toByteArray() + ByteArray(3)) + record(PipeRecords.BLOB, ByteArray(5)))
        assertTrue(r.incoming.isEmpty())
    }

    @Test
    fun abortFailsTheCaptureAndABlobAbortWaitsForTheBase64Reply() {
        val r = Rig()
        r.core.sendCaptured("espnowmessages json", "msgs")
        val (id, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = record(PipeRecords.TEXT, "@$id ok 900\n{\"messages\":[".toByteArray(), more = true) + record(PipeRecords.ABORT, ByteArray(0)))
        r.timers.advance(0)
        val c = r.captures.single()
        assertEquals("msgs", c.tag)
        assertTrue("unwinds as silence does: the page asks again", c.timedOut)
        assertTrue(r.messages.any { it.kind == BleMessage.Kind.ERROR && "cut a reply short" in it.text })
        assertTrue("the cut JSON is not echoed", r.incoming.isEmpty())
        // A cut BLOB: the device sends the same window in base64 instead (no body was sent).
        r.core.sendCaptured("fileread \"/a\" 0 2048 bin", "read")
        val (id2, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = record(PipeRecords.BLOB, "@$id2 out 2048\n".toByteArray() + ByteArray(100), more = true) + record(PipeRecords.ABORT, ByteArray(0)))
        r.timers.advance(0)
        assertEquals(1, r.captures.size)
        r.p4(bytes = reply(id2, "ok", """{"success":true,"path":"/a","size":3,"offset":0,"len":3,"eof":true,"enc":"b64","data":"AAEC"}"""))
        r.timers.advance(0)
        assertEquals("b64", FileReadChunk.parse(r.captures.last().text)!!.enc)
        assertNull(r.captures.last().binary)
        // A cut typed reply reaches the console, marked.
        r.core.sendCommand("help")
        val (id3, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = record(PipeRecords.TEXT, "@$id3 ok 900\nline one\nline t".toByteArray(), more = true) + record(PipeRecords.ABORT, ByteArray(0)))
        assertEquals(listOf("line one", "line t"), r.incoming.toList())
    }

    @Test
    fun theStreamsEndSignsOutAndUnwindsRequestsThenItReopensSignedOut() {
        val r = Rig()
        r.core.sendCommand("login admin pw")
        val (loginId, _) = split(r.commands(r.sent()).single())
        r.p4(bytes = reply(loginId, "ok", "[ble] Login successful. User: admin (admin)"))
        assertTrue(r.core.authenticated.value)
        r.core.sendCaptured("status json", "a")
        r.core.sendCaptured("battery json", "b") // waiting behind a
        val changesBefore = r.changes
        // Renewed: the device closes with 2 and reopens at once, signed out.
        assertEquals(PipeSession.Rx.ACCEPTED, r.pipe.device.send(r.pipe.session, Op.CLOSE, 1, le16(PipeConsoleClose.RENEWED)))
        drain(r.pipe.session)
        assertFalse(r.link.open)
        assertFalse(r.core.authenticated.value)
        assertNull(r.core.sessionRole.value)
        assertTrue(r.changes > changesBefore)
        r.timers.advance(0) // unwound on the timer thread
        assertEquals("the outstanding and the waiting capture unwind", listOf("a" to true, "b" to true), r.captures.map { it.tag to it.timedOut })
        assertTrue(r.messages.any { "renewed" in it.text })
        // Nothing can be sent until it reopens; a capture asked meanwhile times out at once.
        r.core.sendCaptured("status json", "c")
        r.timers.advance(0)
        assertTrue(r.captures.last().let { it.tag == "c" && it.timedOut })
        assertFalse(r.link.write("status"))
        r.openStream(2)
        assertTrue(r.link.open)
        assertFalse("each stream starts signed out", r.core.authenticated.value)
        r.core.sendCommand("login admin pw")
        assertEquals(listOf("login admin pw"), r.commands(r.sent()).map { split(it).second })
        // Detach: CONSOLE_WANTED falls, the session (and the relay) stays up.
        r.link.detach()
        assertFalse(r.link.open)
        assertFalse(r.console.wanted)
        assertEquals(PipeSession.State.READY, r.pipe.session.state)
    }

    @Test
    fun otaFramesWaitForCreditInsteadOfFailing() {
        val r = Rig()
        assertEquals(477, r.link.otaChunkCapacity)
        // More than the session window (8 frames) and the console's outbox (16) hold together.
        val frames = 40
        val image = ByteArray(frames * 477) { (it % 251).toByte() }
        for (i in 0 until frames) {
            assertTrue("frame $i queued", r.link.writeOta(i * 477L, image.copyOfRange(i * 477, (i + 1) * 477)))
        }
        r.core.sendCaptured("otawrite status", "ota")
        assertFalse("payload too long", r.link.writeOta(0, ByteArray(478)))
        val got = ArrayList(r.sent())
        assertTrue("the 4 KiB window holds only part of the burst: ${got.size}", got.size < frames + 1)
        var rounds = 0
        while (got.size < frames + 1) {
            // The device consumes and grants more credit; the engine moves queued records; our
            // retry timer feeds the console's outbox again.
            val s = r.pipe.session
            assertEquals(PipeSession.Rx.ACCEPTED, r.pipe.device.send(s, Op.CREDIT, 1, le32(s.find(1)!!.sent + 4096L)))
            r.console.drainTo(s)
            r.timers.advance(20)
            got += r.sent()
            assertTrue(++rounds < 20)
        }
        assertEquals(frames, got.count { it.first == PipeRecords.BINARY })
        assertEquals("the checkpoint follows the burst, in order", PipeRecords.COMMAND, got.last().first)
        // The checkpoint is a request (framed); the OTA frames are not (BINARY records, no id).
        assertEquals("otawrite status", split(String(got.last().third)).second)
        for ((i, rec) in got.dropLast(1).withIndex()) {
            assertArrayEquals(PipeRecords.otaFrame(i * 477L, image.copyOfRange(i * 477, (i + 1) * 477)), rec.third)
        }
    }

    @Test
    fun commandLengthFollowsTheStreamsLineLimitPrefixIncluded() {
        val r = Rig(info.replace("\"line\":511", "\"line\":100"))
        assertEquals(100, r.link.commandCapacity)
        assertFalse(r.link.write("x".repeat(101)))
        assertTrue(r.messages.any { it.kind == BleMessage.Kind.ERROR && "too long" in it.text })
        assertTrue(r.link.write("y".repeat(100)))
        // A newline goes as a space, as the device maps CR/LF itself on the direct link.
        assertTrue(r.link.write("echo a\nb"))
        assertEquals(listOf("y".repeat(100), "echo a b"), r.commands(r.sent()))
        // Through the request layer the `@<id> ` prefix counts: 97 + "@1 " fits, 98 does not.
        r.core.sendCommand("z".repeat(97))
        assertEquals(listOf("@1 " + "z".repeat(97)), r.commands(r.sent()))
        r.core.sendCommand("z".repeat(98))
        assertTrue(r.commands(r.sent()).isEmpty())
        val full = Rig()
        assertEquals(511, full.link.commandCapacity)
        assertTrue(full.link.write("z".repeat(511)))
        assertFalse(full.link.write("z".repeat(512)))
    }

    @Test
    fun anUnknownCloseReasonReadsAsAnError() {
        val unknown = PhoneLinkConsole.endText(PipeSession.EndHow.PEER_CLOSE, 6)
        assertTrue(unknown, "closed with an error" in unknown)
        assertFalse(unknown, "closed by HardwareOne" in unknown)
        assertTrue("closed with an error" in PhoneLinkConsole.endText(PipeSession.EndHow.PEER_CLOSE, 0xFFFF))
        // The known reasons keep their own text; 0 (normal) is not an error.
        assertFalse("with an error" in PhoneLinkConsole.endText(PipeSession.EndHow.PEER_CLOSE, PipeConsoleClose.NORMAL))
        assertTrue("signed this console out" in PhoneLinkConsole.endText(PipeSession.EndHow.PEER_CLOSE, PipeConsoleClose.REVOKED))
    }
}
