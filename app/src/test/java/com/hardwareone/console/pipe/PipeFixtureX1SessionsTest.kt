package com.hardwareone.console.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Firmware fixture X1, `phone_pipe_v2_sessions.json` (inner protocol 1 with the 1.0 capability
 * word: caps 3 in HELLO and HELLO_ACK), copied verbatim from hardwareone-idf
 * `tools/ble_secure/fixtures/` (SHA-256 checked below): four complete sessions (ATT MTU 64, 244,
 * 247, 517) written by the P4's production adapter against a scripted phone: relay streams, the
 * console stream (slot 2) with every record type, LINK_STATE both ways and every console CLOSE
 * reason, ended by the phone's RESET 18 (PAUSED).
 *
 * Each session is replayed from the phone's side the way the firmware's reference phone replays it
 * (`hw1peer/tests/test_x1.py`): the P4's values are opened with Android's own [PipeSecureChannel]
 * and handed to a [PipeSession] at their `t_ms`; the session's timers run every millisecond and its
 * frames go out through a 30 ms gate, sealed by the same channel. Every phone value after the
 * handshake must equal the fixture's, in order, byte for byte (inner frame and sealed value).
 *
 * Only the X1 script's own actions are injected (the fixture's `phone_rules`: "OPEN_ERR, FIN,
 * LINK_STATE, RESET, COMMAND and BINARY are the script's"), each derived from the fixture's phone
 * frames, never from what the session sent:
 *  - a relay OPEN_OK: the TCP connect completes ([PipeSession.connected]) at that frame's time;
 *  - a relay OPEN_ERR 16: the relay switch goes off just before that OPEN's last fragment is
 *    delivered, so the session refuses it by itself and announces the change with its own
 *    LINK_STATE;
 *  - a LINK_STATE whose flags differ from the session's: the flags change then;
 *  - console DATA: each COMMAND/BINARY record is handed to [PipeSession.consoleSend] at the time of
 *    the frame carrying its first byte;
 *  - relay DATA: the stream's bytes are one TCP read at its first DATA frame;
 *  - FIN: TCP EOF; the stream-0 RESET 18: [PipeSession.endSession].
 * Everything else (HELLO_ACK, console OPEN_OK, CREDIT, PONG, CLOSE_ACK, the LINK_STATE after
 * refusing 16, DATA framing and order) comes from the session.
 *
 * Timing: the X1 phone queued its scripted answers between two 1 ms steps, so a scripted answer
 * left at least 1 ms after the P4 frame that caused it. The session answers a console OPEN, and
 * refuses a relay OPEN with 16, inside `receive`, so those go out in the same millisecond when the
 * gate is open: the console OPEN_OKs of streams 1, 5, 6, 7 and 9 (8's waited for the 30 ms gap),
 * the OPEN_ERR 16 and the LINK_STATE queued behind it leave 1 ms earlier than in the fixture. Every
 * other phone frame leaves at the fixture's exact millisecond, and no byte changes.
 */
class PipeFixtureX1SessionsTest {

    private class Script {
        val pre = HashMap<Int, MutableList<(PipeSession, Long) -> Unit>>()
        val post = HashMap<Long, MutableList<(PipeSession, Long) -> Unit>>()
        fun pre(i: Int, a: (PipeSession, Long) -> Unit) { pre.getOrPut(i) { ArrayList() } += a }
        fun post(t: Long, a: (PipeSession, Long) -> Unit) { post.getOrPut(t) { ArrayList() } += a }
    }

    private class Replay(val mtu: Int, val link: V2Link, val expected: List<FxFrame>)

    private companion object {
        const val SHA256 = "41ee11cb0a3ead9555cd4cec5c8be7000371c061121287f9dd151c393f4b73ae"
        val MTUS = listOf(64, 244, 247, 517)
        val replays = HashMap<Int, Replay>()

        fun phoneFrames(frames: List<FxFrame>) = frames.drop(5).filter { !it.fromP4 }

        /** The scripted actions behind X1's phone frames (see the class comment). */
        private fun deriveScript(frames: List<FxFrame>): Script {
            val script = Script()
            val kinds = HashMap<Int, Int>()
            val openLast = HashMap<Int, Int>()
            for (f in frames.drop(5)) if (f.fromP4 && f.op == "OPEN") {
                if (f.flags and PipeWire.FIRST != 0) kinds[f.stream] = f.body[6].toInt() and 0xff
                if (f.flags and PipeWire.LAST != 0) openLast[f.stream] = f.i
            }
            val console = kinds.filterValues { it == PipeTarget.LOCAL }.keys
            var flags = PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED
            val up = LinkedHashMap<Int, java.io.ByteArrayOutputStream>()
            val offsets = HashMap<Int, MutableList<Pair<Int, Long>>>()
            val relayFirst = HashMap<Int, Long>()
            for (f in phoneFrames(frames)) {
                val id = f.stream
                val t = f.t
                when {
                    f.op == "OPEN_OK" && id !in console -> script.post(t) { s, now -> s.connected(id, now) }
                    f.op == "OPEN_ERR" -> {
                        assertTrue(id !in console && u16(f.body, 0) == PipeError.SERVICE_OFF.code)
                        script.pre(openLast.getValue(id)) { s, _ -> s.setRelayOn(false) }
                        flags = flags and PipeWire.PHONE_RELAY_ON.inv()
                    }
                    f.op == "LINK_STATE" && (f.body[0].toInt() and 0xff) != flags -> {
                        val next = f.body[0].toInt() and 0xff
                        flags = next
                        script.post(t) { s, _ ->
                            s.setRelayOn(next and PipeWire.PHONE_RELAY_ON != 0)
                            s.setConsoleWanted(next and PipeWire.PHONE_CONSOLE_WANTED != 0)
                        }
                    }
                    f.op == "FIN" -> script.post(t) { s, _ -> s.tcpEof(id) }
                    f.op == "RESET" -> {
                        assertEquals(0, id)
                        val code = PipeError.of(u16(f.body, 0))!!
                        script.post(t) { s, _ -> s.endSession(code) }
                    }
                    f.op == "DATA" -> {
                        val buf = up.getOrPut(id) { java.io.ByteArrayOutputStream() }
                        offsets.getOrPut(id) { ArrayList() } += buf.size() to t
                        buf.write(f.body)
                        relayFirst.putIfAbsent(id, t)
                    }
                    f.op in setOf("HELLO_ACK", "OPEN_OK", "CREDIT", "PONG", "CLOSE_ACK", "LINK_STATE") -> {} // the session's own
                    else -> throw AssertionError("unexpected phone ${f.op} in X1 ($f)")
                }
            }
            for ((id, buf) in up) {
                val data = buf.toByteArray()
                if (id in console) {
                    for (r in parseRecordsAt(data)) {
                        val t = offsets.getValue(id).filter { it.first <= r.offset }.maxOf { it.second }
                        val record = data.copyOfRange(r.offset, r.offset + 4 + r.third.size)
                        script.post(t) { s, _ -> assertTrue("consoleSend", s.consoleSend(record)) }
                    }
                } else {
                    script.post(relayFirst.getValue(id)) { s, _ -> assertEquals(data.size, s.tcpRead(id, data, 0, data.size)) }
                }
            }
            return script
        }

        fun replay(mtu: Int): Replay = replays.getOrPut(mtu) {
            val frames = x1Frames(mtu)
            val start = frames[4].t // CONFIRM_ACK verified: the session (and its HELLO deadline) starts
            val link = V2Link(mtu, start)
            val script = deriveScript(frames)
            val p4At = frames.drop(5).filter { it.fromP4 }.groupBy { it.t }
            val end = frames.last().t + 200
            for (t in start until end) {
                for (f in p4At[t].orEmpty()) {
                    script.pre[f.i]?.forEach { it(link.session, t) }
                    assertTrue("MTU $mtu: P4 $f refused (${link.session.error})", link.p4(f.value, t))
                }
                script.post[t]?.forEach { it(link.session, t) }
                link.step(t)
                if (link.over) break
            }
            Replay(mtu, link, phoneFrames(frames))
        }

        fun describe(inner: ByteArray): String {
            val f = WireFrame(inner)
            return "${PipeOp.of(f.op)?.name} stream ${f.id} seq ${f.seq} flags ${f.flags} body ${toHex(f.body).take(24)}"
        }
    }

    @Test
    fun x1IsTheFirmwareFileWithTheV2Constants() {
        assertEquals(SHA256, X1.sha256)
        val j = X1.json
        assertEquals(PipeWire.VERSION, j.getInt("inner_version"))
        assertEquals(PipeWire.MAX_STREAMS, j.getInt("max_streams"))
        assertEquals(PipeWire.P4_CONSOLE_OFFERED, j.getInt("p4_flags"))
        assertEquals(PipeWire.PHONE_RELAY_ON or PipeWire.PHONE_CONSOLE_WANTED, j.getInt("phone_flags"))
        val flags = j.getJSONObject("flags")
        assertEquals(PipeWire.P4_CONSOLE_OFFERED, flags.getJSONObject("p4").getInt("CONSOLE_OFFERED"))
        assertEquals(PipeWire.PHONE_RELAY_ON, flags.getJSONObject("phone").getInt("RELAY_ON"))
        assertEquals(PipeWire.PHONE_CONSOLE_WANTED, flags.getJSONObject("phone").getInt("CONSOLE_WANTED"))
        assertEquals(PipeWire.FLAG_MUST_UNDERSTAND, flags.getInt("must_understand"))
        val caps = j.getJSONObject("caps")
        assertEquals(PipeWire.CAP_RELAY, caps.getLong("RELAY"))
        assertEquals(PipeWire.CAP_CONSOLE, caps.getLong("CONSOLE"))
        assertEquals(PipeWire.CAP_KNOWN, caps.getLong("p4"))
        assertEquals(PipeWire.CAP_KNOWN, caps.getLong("phone"))
        assertEquals(PipeSecret.SALT, j.getString("label_ascii"))
        assertEquals(PipeSecret.ITERATIONS.toLong(), j.getLong("pbkdf2_iterations"))
        // Android derives the fixture's PSK from its passphrase, and its keys are the golden's.
        val ok = PipeSecret.normalize(j.getString("passphrase_utf8")) as PipeSecret.Result.Ok
        assertEquals(PipeSecret.Kind.PASSPHRASE, ok.kind)
        assertEquals(j.getString("psk_hex"), toHex(PipeSecret.derivePsk(ok.bytes)))
        for (name in listOf("psk_hex", "phone_private_key_hex", "phone_public_key_hex", "device_private_key_hex", "device_public_key_hex",
            "phone_nonce_hex", "device_nonce_hex", "shared_secret_hex", "phone_to_p4_key_hex", "p4_to_phone_key_hex")) {
            assertEquals(name, PipeFixture.string(name), j.getString(name))
        }
        for (mtu in MTUS) {
            val s = x1Session(mtu)
            assertEquals(PipeWire.valueLimit(mtu), s.getInt("value_limit"))
            assertEquals(PipeWire.frameLimit(mtu), s.getInt("inner_capacity"))
            assertEquals(PipeWire.frameLimit(mtu) - PipeWire.HEADER, s.getInt("max_data_body"))
            val frames = x1Frames(mtu)
            assertEquals(frames.indices.toList(), frames.map { it.i })
            for (f in frames.filter { it.inner != null }) {
                assertEquals("$f size", f.inner!!.size + PipeWire.SECURE_OVERHEAD, f.value.size)
                assertEquals("$f header", listOf(1, f.op, f.stream, f.seq, f.body.size, f.flags, 0),
                    WireFrame(f.inner).let { w -> listOf(w.version, PipeOp.of(w.op)?.name, w.id, w.seq, w.length, w.flags, w.reserved) })
            }
        }
        // The golden transcript's pipe HELLO and HELLO_ACK are the MTU-247 session's first DATA values.
        val f = x1Frames(247)
        assertArrayEquals(vector("p4_to_phone_data_hex"), f[5].value)
        assertArrayEquals(vector("p4_to_phone_plaintext_hello_hex"), f[5].inner)
        assertArrayEquals(vector("phone_to_p4_data_hex"), f[6].value)
        assertArrayEquals(vector("phone_to_p4_plaintext_hello_ack_hex"), f[6].inner)
    }

    /** Every phone value after the handshake equals the fixture's, in order, at all four MTUs. */
    @Test
    fun x1PhoneFramesByteForByte() {
        var total = 0
        for (mtu in MTUS) {
            val r = replay(mtu)
            for ((k, pair) in r.link.sent.zip(r.expected).withIndex()) {
                val (mine, theirs) = pair
                assertEquals("MTU $mtu, phone frame $k ($theirs): sent ${describe(mine.inner)} at ${mine.t}, fixture ${describe(theirs.inner!!)}",
                    toHex(theirs.inner), toHex(mine.inner))
                assertEquals("MTU $mtu ${theirs.i} value", toHex(theirs.value), toHex(mine.value))
            }
            assertEquals("MTU $mtu frame count", r.expected.size, r.link.sent.size)
            total += r.link.sent.size
        }
        assertEquals(149 + 55 + 55 + 49, total)
    }

    /** Every phone frame leaves at the fixture's millisecond, except the in-receive answers (1 ms early). */
    @Test
    fun x1SendTimes() {
        val early = listOf("OPEN_OK" to 1, "OPEN_ERR" to 4, "LINK_STATE" to 0, "OPEN_OK" to 5, "OPEN_OK" to 6, "OPEN_OK" to 7, "OPEN_OK" to 9)
        for (mtu in MTUS) {
            val r = replay(mtu)
            val drift = r.link.sent.zip(r.expected).map { (mine, theirs) -> Triple(theirs.op!!, theirs.stream, mine.t - theirs.t) }
            assertEquals("MTU $mtu", early, drift.filter { it.third != 0L }.map { it.first to it.second })
            assertTrue("MTU $mtu", drift.all { it.third == 0L || it.third == -1L })
        }
    }

    /** What the session produced by itself (not the script) covers every automatic frame kind. */
    @Test
    fun x1PhoneFrameKinds() {
        for (mtu in MTUS) {
            val ops = replay(mtu).link.sent.map { it.frame.op }.toSet()
            assertTrue("MTU $mtu: $ops", setOf(Op.HELLO_ACK, Op.OPEN_OK, Op.OPEN_ERR, Op.CREDIT, Op.PONG, Op.CLOSE_ACK, Op.LINK_STATE, Op.DATA,
                Op.FIN, Op.RESET).all { it in ops })
        }
    }

    /** Each console stream's bytes, as the sink got them, are exactly the fixture's P4 records. */
    @Test
    fun x1ConsoleRecordsDelivered() {
        val streams = X1.json.getJSONObject("targets").getJSONObject("console").getJSONArray("streams").let { a -> List(a.length()) { a.getInt(it) } }
        for (mtu in MTUS) {
            val console = replay(mtu).link.console
            val records = x1Session(mtu).getJSONArray("console_records")
            val expected = LinkedHashMap<Int, MutableList<Triple<Int, Int, String>>>()
            var p4Records = 0
            for (k in 0 until records.length()) {
                val r = records.getJSONObject(k)
                if (r.getString("dir") != "p4_to_phone") continue
                assertTrue(r.getString("verdict") in setOf("deliver", "skip", "ignore"))
                expected.getOrPut(r.getInt("stream")) { ArrayList() } += Triple(r.getInt("code"), r.getInt("flags"), r.getString("payload_hex"))
                p4Records++
            }
            assertTrue(p4Records > 0)
            assertEquals("MTU $mtu", streams, console.opens)
            for (id in console.opens) {
                val got = parseRecords(console.bytes.getValue(id).toByteArray()).map { Triple(it.first, it.second, toHex(it.third)) }
                assertEquals("MTU $mtu stream $id", expected[id].orEmpty(), got)
                // The same bytes through the app's own record layer: every record accepted.
                val a = PipeRecords.Assembler()
                val raw = console.bytes.getValue(id).toByteArray()
                assertTrue("MTU $mtu stream $id: Android's assembler accepts the P4's records", a.feed(raw, 0, raw.size) {})
            }
            assertTrue(expected.keys.all { it in console.opens })
            // The phone-to-P4 records the fixture lists are the ones the script sent.
            for (k in 0 until records.length()) {
                val r = records.getJSONObject(k)
                if (r.getString("dir") == "phone_to_p4") assertTrue(r.getString("record") in setOf("COMMAND", "BINARY"))
            }
        }
    }

    /**
     * Console CLOSE reasons 3, 1, 2, 4, 5 reach the sink; the last console and the session end with
     * our RESET 18; relay 2 closed normally, 3 cancelled, 4 refused at admission.
     */
    @Test
    fun x1StreamEnds() {
        for (mtu in MTUS) {
            val link = replay(mtu).link
            assertEquals("MTU $mtu", listOf(
                Triple(1, PipeSession.EndHow.PEER_CLOSE, 3), Triple(5, PipeSession.EndHow.PEER_CLOSE, 1), Triple(6, PipeSession.EndHow.PEER_CLOSE, 2),
                Triple(7, PipeSession.EndHow.PEER_CLOSE, 4), Triple(8, PipeSession.EndHow.PEER_CLOSE, 5), Triple(9, PipeSession.EndHow.SESSION, 18),
            ), link.console.endList())
            assertEquals("MTU $mtu", listOf(2 to "close:0", 3 to "close:1", 4 to "open_err:16"), link.relayEnds())
            assertEquals("stream 4 was refused before admission", 2, link.admitted.size)
            assertEquals(mapOf(PipeError.SERVICE_OFF to 1), link.refused)
        }
    }

    @Test
    fun x1RelayTargetsAndBytes() {
        val t = X1.json.getJSONObject("targets")
        for (mtu in MTUS) {
            val link = replay(mtu).link
            val (a, b) = link.admitted
            assertEquals(listOf(PipeTarget.IPV4, t.getJSONObject("relay").getString("ipv4"), 443), listOf(a.type, a.hostString(), a.port))
            assertEquals(PipeTarget.IPV6, b.type)
            assertEquals(java.net.InetAddress.getByName(t.getJSONObject("relay_cancelled").getString("ipv6")), java.net.InetAddress.getByName(b.hostString()))
            assertFalse("toString hides destinations", a.toString().contains("192.0.2") || b.toString().contains("2001"))
            assertEquals(1100, link.relayed.getValue(2).size())
            assertEquals(40, link.relayed.getValue(3).size())
        }
    }

    /** The phone's RESET 18 (PAUSED) ended every session; nothing failed on the way. */
    @Test
    fun x1SessionEnd() {
        for (mtu in MTUS) {
            val r = replay(mtu)
            val s = r.link.session
            assertEquals(PipeSession.State.FAILED, s.state)
            assertEquals(PipeSession.EndKind.LOCAL_RESET, s.endKind)
            assertEquals(PipeError.PAUSED, s.error)
            assertEquals("nothing more to send", 0, s.failureFrame(ByteArray(32)))
            assertEquals("the phone never PINGed (the P4's RX went quiet first)", 0, r.link.random.pings)
            assertEquals(2, r.expected.count { it.op == "PONG" })
            assertArrayEquals(hex(X1.json.getJSONObject("pipe_nonces").getString("p4_hex")), s.deviceNonce)
            val end = x1Session(mtu).getJSONObject("p4_end")
            assertEquals("Paused", end.getString("error"))
            assertTrue(end.getBoolean("peer_reset"))
            assertFalse(end.getBoolean("strike"))
        }
    }

    @Test
    fun x1FlagsAndHelloAck() {
        for (mtu in MTUS) {
            val ack = replay(mtu).link.sent[0].frame
            assertEquals(Op.HELLO_ACK, ack.op)
            assertArrayEquals(X1_PHONE_PIPE_NONCE, ack.body.copyOfRange(8, 16))
            assertEquals(X1.json.getInt("max_streams"), ack.body[16].toInt())
            assertEquals(X1.json.getInt("phone_flags"), ack.body[17].toInt())
            assertEquals(x1Session(mtu).getInt("inner_capacity"), u16(ack.body, 18))
            assertEquals(PipeWire.HELLO_ACK_SIZE, ack.body.size)
            assertEquals(X1.json.getJSONObject("caps").getLong("phone"), u32(ack.body, 20))
            // The P4's HELLO announced caps 3 too: both features in common for the whole session.
            assertEquals(X1.json.getJSONObject("caps").getLong("p4"), u32(WireFrame(x1Frames(mtu)[5].inner!!).body, 12))
        }
    }

    /** The INFO payload the P4 writes in these sessions, through the app's console endpoint. */
    @Test
    fun x1InfoReachesTheConsoleEndpoint() {
        val info = PipeConsole.Info(X1.json.getString("info_utf8"))
        assertEquals(1, info.version)
        assertEquals("0.0.0-fixture", info.firmware)
        assertEquals("HardwareOne", info.model)
        assertEquals(PipeRecords.COMMAND_MAX, info.lineMax)
        assertEquals(PipeRecords.BINARY_MAX, info.binaryMax)
        assertEquals(true, info.authenticated)
        assertEquals(false, info.resume)
        val first = parseRecords(replay(247).link.console.bytes.getValue(1).toByteArray()).first()
        assertEquals(PipeRecords.INFO, first.first)
        assertEquals(X1.json.getString("info_utf8"), String(first.third, Charsets.UTF_8))
    }
}
