package com.hardwareone.console.pipe

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * Firmware fixture X1 v1, `phone_pipe_v1_sessions.json`, copied verbatim from hardwareone-idf
 * `tools/ble_secure/fixtures/` (SHA-256 checked below): four complete HW1-PIPE-v1 sessions at ATT MTU
 * 64, 244, 247 and 517, written by the P4's production adapter with inner protocol v1, frozen since
 * firmware-003 and still pinned by the firmware (`test_phone_fixture_pins.py`).
 *
 * The app now speaks inner protocol v2 only (firmware-009 §6.1, A3): the byte-for-byte replays of
 * these v1 sessions are retired, replaced by [PipeFixtureX1V2SessionsTest] on X1 v2. What still holds
 * for v1, and is checked here:
 *
 *  - the file itself: its pin, its stage-4 sizing, its script, and that it extends the frozen v1
 *    golden transcript (`phone_secure_channel_v1_vectors.json`);
 *  - the outer channel is unchanged: at every MTU Android's secure HELLO and CONFIRM are the
 *    fixture's values byte for byte, and Android accepts the P4's handshake values;
 *  - a v1 P4 is told so: its v1 pipe HELLO (header byte 1, two streams) gets, as Android's first and
 *    only inner frame, exactly the version signal `01 25 0000 00000000 0200 03 00 | 0200` at outer
 *    counter 1 (firmware-009 §5.4, §6.2 #8), and the session ends as a version mismatch.
 */
class PipeFixtureX1SessionsTest {

    // ---- The fixture ------------------------------------------------------------------------

    private class Fx(o: JSONObject) {
        val i = o.getInt("i")
        val t = o.getLong("t_ms")
        val fromP4 = o.getString("dir") == "p4_to_phone"
        val att: String = o.getString("att")
        val kind: String = o.getString("kind")
        val value: ByteArray = hex(o.getString("value_hex"))
        val counter: Long? = if (o.has("counter")) o.getLong("counter") else null
        val op: String? = o.optString("op").ifEmpty { null }
        val stream: Int? = if (o.has("stream")) o.getInt("stream") else null
        val seq: Long? = if (o.has("seq")) o.getLong("seq") else null
        val flags: Int? = if (o.has("flags")) o.getInt("flags") else null
        val body: ByteArray? = if (o.has("body_hex")) hex(o.getString("body_hex")) else null
        val inner: ByteArray? = if (o.has("inner_hex")) hex(o.getString("inner_hex")) else null
        override fun toString(): String = "frame $i ($kind${op?.let { " $it" } ?: ""}${stream?.let { " s$it" } ?: ""} @${t}ms)"
    }

    private class FxSession(o: JSONObject) {
        val mtu = o.getInt("att_mtu")
        val valueLimit = o.getInt("value_limit")
        val innerCapacity = o.getInt("inner_capacity")
        val maxDataBody = o.getInt("max_data_body")
        val frames: List<Fx> = o.getJSONArray("frames").let { a -> List(a.length()) { Fx(a.getJSONObject(it)) } }
        val phoneFrames: List<Fx> get() = frames.filter { !it.fromP4 }
    }

    /**
     * X1's `script`. Each line must match its pattern in full (the wording is fixed, only the
     * numbers are captured), so a reworded or reordered script fails here rather than being
     * silently reinterpreted.
     */
    private class Script(a: JSONArray) {
        val lines: List<String> = List(a.length()) { a.getString(it) }

        private fun numbers(k: Int, pattern: String): List<Long> =
            Regex(pattern).matchEntire(lines[k])?.groupValues?.drop(1)?.map { it.toLong() }
                ?: throw AssertionError("script line ${k + 1} does not read '$pattern': '${lines[k]}'")

        private val l1 = numbers(0, """secure HELLO, HELLO_ACK, CONFIRM, CONFIRM_ACK; pipe HELLO \(counter (\d+), seq (\d+)\) and HELLO_ACK""")
        private val l2 = numbers(1, """stream 1: OPEN IPv4, OPEN_OK (\d+); P4 uploads (\d+) bytes, stops at (\d+); phone CREDIT (\d+)\+(\d+)""")
        private val l3 = numbers(2, """phone sends (\d+) bytes, P4 reads them and grants CREDIT (\d+); phone PING, P4 PONG""")
        private val l4 = numbers(3, """five idle seconds with a live stream: P4 PING, phone PONG; phone FIN (\d+); P4 CLOSE (\d+), phone CLOSE_ACK""")
        private val l5 = numbers(4, """stream 2: OPEN DNS \(two fragments at MTU (\d+)\), OPEN_OK (\d+), (\d+) bytes up, (\d+) down, P4 CLOSE (\d+), CLOSE_ACK""")

        /** Line 1: the P4's pipe HELLO is outer counter 1, inner sequence 0. */
        val helloCounter = l1[0]
        val helloSeq = l1[1]
        /** Line 2: stream 1's OPEN_OK limit, the P4's upload, where it stops, and the phone's CREDIT as consumed + window. */
        val openOk1 = l2[0]
        val upload1 = l2[1]
        val stopsAt = l2[2]
        val creditConsumed = l2[3]
        val creditWindow = l2[4]
        /** Line 3: the bytes the phone's application sends on stream 1, and the P4's CREDIT for them. */
        val phoneSends = l3[0]
        val p4Credit = l3[1]
        /** Line 4: "five idle seconds" before the P4's PING; the phone's FIN; the P4's CLOSE reason. */
        val idleMs = 5_000L
        val fin = l4[0]
        val close1 = l4[1]
        /** Line 5: the MTU at which stream 2's OPEN is "two fragments"; its OPEN_OK limit, bytes each way, CLOSE reason. */
        val fragmentMtu = l5[0].toInt()
        val openOk2 = l5[1]
        val p4Sends2 = l5[2]
        val phoneSends2 = l5[3]
        val close2 = l5[4]

        /**
         * What the phone's application does, in order, as the replays record it ([Replay.app]):
         * stream 1's TCP connect completes (OPEN_OK); the relay consumes the [creditConsumed] bytes
         * the phone's CREDIT is computed from; the relay sends [phoneSends] bytes; it EOFs (FIN);
         * stream 2's connect completes; the relay sends [phoneSends2] bytes.
         */
        fun application(): List<String> = listOf(
            "connect 1", "relay 1 $creditConsumed", "tcp 1 $phoneSends", "eof 1", "connect 2", "tcp 2 $phoneSends2",
        )
    }

    private companion object {
        const val RESOURCE = "/pipe/phone_pipe_v1_sessions.json"
        /** firmware-003 §3 / firmware-004 §5 (`19ce9539…58c9`), unchanged since and pinned by the firmware. */
        const val SHA256 = "19ce9539fdd676eefa3ad624625a6772a399c6e3662efe7c7bdf8585bfc758c9"
        /** Phone clock at the CCCD write: any elapsedRealtime-like value (0 means "not yet" to the engine). */
        const val BASE = 1_000_000L

        val raw: ByteArray by lazy {
            PipeFixtureX1SessionsTest::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
                ?: throw AssertionError("missing test resource $RESOURCE")
        }
        val json: JSONObject by lazy { JSONObject(String(raw, Charsets.UTF_8)) }
        val sessions: List<FxSession> by lazy {
            json.getJSONArray("sessions").let { a -> List(a.length()) { FxSession(a.getJSONObject(it)) } }
        }
        val script: Script by lazy { Script(json.getJSONArray("script")) }
        val psk: ByteArray by lazy {
            val ok = PipeSecret.normalize(json.getString("passphrase_utf8")) as PipeSecret.Result.Ok
            PipeSecret.derivePsk(ok.bytes)
        }
        /** The frozen v1 golden transcript (its handshake fields are also the v2 golden's). */
        val golden: JSONObject get() = V2Fixtures.goldenV1

        fun fx(name: String): ByteArray = hex(json.getString(name))
        fun session(mtu: Int): FxSession = sessions.single { it.mtu == mtu }
        fun goldenBytes(name: String): ByteArray = hex(golden.getString(name))
    }

    // ---- Tests ------------------------------------------------------------------------------

    /**
     * The resource is the firmware file byte for byte, its sizing fields are the stage-4 rule
     * (V = min(MTU − 3, 512), P = V − 25, DATA body ≤ P − 12), its inner frames are v1 (header byte
     * 1), its constants are the frozen v1 golden transcript's, Android derives the same PSK from its
     * passphrase, and the MTU-247 session opens with exactly the v1 golden's handshake and first DATA
     * values in both directions.
     */
    @Test
    fun x1IsTheFirmwareFileAndExtendsTheGoldenTranscript() {
        assertEquals(SHA256, toHex(MessageDigest.getInstance("SHA-256").digest(raw)))
        assertEquals(listOf(64, 244, 247, 517), sessions.map { it.mtu })
        for (s in sessions) {
            assertEquals("V at ${s.mtu}", PipeWire.valueLimit(s.mtu), s.valueLimit)
            assertEquals("P at ${s.mtu}", PipeWire.frameLimit(s.mtu), s.innerCapacity)
            assertEquals("DATA body at ${s.mtu}", PipeWire.frameLimit(s.mtu) - PipeWire.HEADER, s.maxDataBody)
            assertEquals("frame indexes at ${s.mtu}", s.frames.indices.toList(), s.frames.map { it.i })
            // ATT roles: the P4 writes the CCCD once, then only write commands; the phone only notifies.
            assertEquals(listOf("write_request") + List(s.frames.count { it.fromP4 } - 1) { "write_cmd" }, s.frames.filter { it.fromP4 }.map { it.att })
            assertTrue(s.phoneFrames.all { it.att == "notify" })
            // Each DATA frame's decoded fields are its own value's: outer counter, then the inner header.
            for (f in s.frames.filter { it.inner != null }) {
                val inner = f.inner!!
                assertEquals("$f counter", f.counter, counterOf(f.value))
                assertEquals("$f size", inner.size + PipeWire.SECURE_OVERHEAD, f.value.size)
                assertEquals("$f header (inner v1)", listOf(1, f.op, f.stream, f.seq, f.body!!.size, f.flags, 0),
                    listOf(inner[0].toInt(), PipeOp.of(inner[1].toInt() and 0xff)?.name, u16(inner, 2), u32(inner, 4), u16(inner, 8), inner[10].toInt() and 0xff, inner[11].toInt()))
                assertArrayEquals("$f body", f.body, inner.copyOfRange(PipeWire.HEADER, inner.size))
            }
        }
        assertEquals(golden.getString("psk_hex"), toHex(psk))
        for (name in listOf(
            "psk_hex", "phone_private_key_hex", "phone_public_key_hex", "device_private_key_hex", "device_public_key_hex",
            "phone_nonce_hex", "device_nonce_hex", "shared_secret_hex", "phone_to_p4_key_hex", "p4_to_phone_key_hex",
        )) assertEquals(name, golden.getString(name), json.getString(name))
        assertEquals(golden.getString("passphrase_utf8"), json.getString("passphrase_utf8"))
        assertEquals(golden.getString("label_ascii"), json.getString("label_ascii"))
        assertEquals(golden.getLong("pbkdf2_iterations"), json.getLong("pbkdf2_iterations"))

        val f = session(247).frames
        assertEquals(247, golden.getInt("att_mtu"))
        assertEquals(goldenBytes("hello_hex").toList(), f[1].value.toList())
        assertEquals(goldenBytes("hello_ack_hex").toList(), f[2].value.toList())
        assertEquals(goldenBytes("confirm_hex").toList(), f[3].value.toList())
        assertEquals(goldenBytes("confirm_ack_hex").toList(), f[4].value.toList())
        assertEquals(goldenBytes("p4_to_phone_data_hex").toList(), f[5].value.toList())
        assertEquals(goldenBytes("p4_to_phone_plaintext_hello_hex").toList(), f[5].inner!!.toList())
        assertEquals(goldenBytes("phone_to_p4_data_hex").toList(), f[6].value.toList())
        assertEquals(goldenBytes("phone_to_p4_plaintext_hello_ack_hex").toList(), f[6].inner!!.toList())
        assertEquals(golden.getInt("data_counter_each_direction").toLong(), f[5].counter)
        assertEquals(golden.getInt("data_counter_each_direction").toLong(), f[6].counter)
    }

    /**
     * X1's `script` is what its frames do, at every MTU, and Android's PING rule is its "five idle
     * seconds":
     *  - every line reads as expected ([Script]) and its numbers are these literals;
     *  - per session, the frames' order, with each run of same-direction, same-opcode, same-stream
     *    frames collapsed to one entry, is the script's order (line by line below);
     *  - the frames carry the script's numbers: the P4 HELLO's counter and sequence, both OPEN_OK
     *    limits, the 1100 B upload stopping at 1024 B until the phone's CREDIT 1024 + 4096, the
     *    600 B back and the P4's CREDIT 1624, the FIN 600, CLOSE reasons 0 and 1, stream 2's OPEN in
     *    two fragments only at MTU 64, and 40 B / 30 B on stream 2; the P4's PING comes at least
     *    five seconds after the P4 frame before it, with stream 1 still open;
     *  - [PipeWire.PING_IDLE_MS] is those five seconds (android-002 Q11), so the replays' 5 s and
     *    Android's agree.
     */
    @Test
    fun x1FramesFollowTheScript() {
        val sc = script
        assertEquals(5, sc.lines.size)
        assertEquals(
            listOf(1L, 0L, 1024L, 1100L, 1024L, 1024L, 4096L, 600L, 1624L, 5_000L, 600L, 0L, 64L, 1024L, 40L, 30L, 1L),
            listOf(sc.helloCounter, sc.helloSeq, sc.openOk1, sc.upload1, sc.stopsAt, sc.creditConsumed, sc.creditWindow,
                sc.phoneSends, sc.p4Credit, sc.idleMs, sc.fin, sc.close1, sc.fragmentMtu.toLong(), sc.openOk2, sc.p4Sends2, sc.phoneSends2, sc.close2),
        )
        assertEquals("Android's PING idle rule is the script's five idle seconds", sc.idleMs, PipeWire.PING_IDLE_MS)
        assertEquals(listOf("connect 1", "relay 1 1024", "tcp 1 600", "eof 1", "connect 2", "tcp 2 30"), sc.application())

        val order = listOf(
            // Line 1: secure handshake; pipe HELLO and HELLO_ACK.
            "p4 cccd_enable", "phone secure_hello", "p4 secure_hello_ack", "phone secure_confirm", "p4 secure_confirm_ack",
            "p4 HELLO 0", "phone HELLO_ACK 0",
            // Line 2: OPEN, OPEN_OK, the upload up to 1024 B, the phone's CREDIT, the rest of the upload.
            "p4 OPEN 1", "phone OPEN_OK 1", "p4 DATA 1", "phone CREDIT 1", "p4 DATA 1",
            // Line 3: 600 B back, the P4's CREDIT, phone PING, P4 PONG.
            "phone DATA 1", "p4 CREDIT 1", "phone PING 0", "p4 PONG 0",
            // Line 4: idle, P4 PING, phone PONG, FIN, CLOSE 0, CLOSE_ACK.
            "p4 PING 0", "phone PONG 0", "phone FIN 1", "p4 CLOSE 1", "phone CLOSE_ACK 1",
            // Line 5: stream 2.
            "p4 OPEN 2", "phone OPEN_OK 2", "p4 DATA 2", "phone DATA 2", "p4 CLOSE 2", "phone CLOSE_ACK 2",
        )
        for (s in sessions) {
            val m = "MTU ${s.mtu}"
            val names = s.frames.map { "${if (it.fromP4) "p4" else "phone"} ${it.op?.let { op -> "$op ${it.stream}" } ?: it.kind}" }
            assertEquals("$m frame order (runs collapsed)", order, names.filterIndexed { k, n -> k == 0 || names[k - 1] != n })

            fun p4(op: String, id: Int) = s.frames.filter { it.fromP4 && it.op == op && it.stream == id }
            fun phone(op: String, id: Int) = s.phoneFrames.filter { it.op == op && it.stream == id }
            fun total(frames: List<Fx>) = frames.sumOf { it.body!!.size }.toLong()
            val hello = p4("HELLO", 0).single()
            assertEquals("$m P4 HELLO counter, seq", listOf(sc.helloCounter, sc.helloSeq), listOf(hello.counter, hello.seq))
            assertEquals("$m OPEN_OK limits", listOf(sc.openOk1, sc.openOk2), listOf(1, 2).map { u32(phone("OPEN_OK", it).single().body!!, 0) })
            val credit = phone("CREDIT", 1).single()
            assertEquals("$m P4 upload, and the part before the phone's CREDIT", listOf(sc.upload1, sc.stopsAt),
                listOf(total(p4("DATA", 1)), total(p4("DATA", 1).filter { it.i < credit.i })))
            assertEquals("$m phone CREDIT", sc.creditConsumed + sc.creditWindow, u32(credit.body!!, 0))
            assertEquals("$m the CREDIT is for what the P4 stopped at", sc.stopsAt, sc.creditConsumed)
            assertEquals("$m phone bytes on stream 1, P4 CREDIT, FIN", listOf(sc.phoneSends, sc.p4Credit, sc.fin),
                listOf(total(phone("DATA", 1)), u32(p4("CREDIT", 1).single().body!!, 0), u32(phone("FIN", 1).single().body!!, 0)))
            assertEquals("$m CLOSE reasons", listOf(sc.close1, sc.close2), listOf(1, 2).map { u16(p4("CLOSE", it).single().body!!, 0).toLong() })
            assertEquals("$m stream 2 OPEN fragments", if (s.mtu == sc.fragmentMtu) 2 else 1, p4("OPEN", 2).size)
            assertEquals("$m stream 2 bytes each way", listOf(sc.p4Sends2, sc.phoneSends2), listOf(total(p4("DATA", 2)), total(phone("DATA", 2))))
            val p4Ping = p4("PING", 0).single()
            assertTrue("$m P4 PING after five idle seconds", p4Ping.t - s.frames[p4Ping.i - 1].t >= sc.idleMs)
            assertTrue("$m stream 1 still open at the P4 PING", p4("CLOSE", 1).single().i > p4Ping.i)
        }
    }

    /**
     * The outer channel is unchanged and a v1 P4 hears the version signal, at every MTU: Android's
     * secure HELLO and CONFIRM are the fixture's values byte for byte; once CONFIRM_ACK verifies,
     * the P4's v1 pipe HELLO (header byte 1, two streams, no flags) is refused as a version mismatch,
     * and Android's first and only inner frame is exactly the v1-header version signal at outer
     * counter 1; nothing else follows. At MTU 247 that value is X2 v2's `version_reset_v1_header`.
     */
    @Test
    fun aV1P4GetsTheUnchangedHandshakeAndThenTheVersionSignalAtEveryMtu() {
        for (s in sessions) {
            val m = "MTU ${s.mtu}"
            val phone = V2Phone(s.mtu, psk, fx("phone_private_key_hex"), FakeRandom(fx("phone_nonce_hex"), hex(json.getJSONObject("pipe_nonces").getString("phone_hex"))),
                BASE, emptyList())
            val hello = s.frames.first { it.fromP4 && it.op == "HELLO" }
            assertEquals("$m: the P4's v1 HELLO", listOf(1, 2, 0), listOf(hello.inner!![0].toInt(), hello.inner[12 + 8].toInt(), hello.inner[12 + 9].toInt()))
            for (f in s.frames.takeWhile { it.i <= hello.i }) {
                phone.advanceTo(f.t + BASE)
                if (!f.fromP4) continue
                if (f.kind == "cccd_enable") phone.subscribe() else phone.write(f.value)
            }
            phone.runFor(1_000)
            val expectedHandshake = s.frames.filter { !it.fromP4 && it.inner == null }.map { toHex(it.value) }
            assertEquals("$m: HELLO and CONFIRM are the fixture's", expectedHandshake, phone.sent.take(2).map { toHex(it.value) })
            assertEquals("$m: one value after the handshake", 3, phone.sent.size)
            val signal = phone.sent[2]
            assertEquals("$m", toHex(PipeWire.VERSION_SIGNAL), toHex(signal.inner!!))
            assertEquals("$m", "0125000000000000020003000200", toHex(signal.inner))
            assertEquals("$m: the first secure DATA value", 1L, counterOf(signal.value))
            assertEquals("$m", PipeError.UNSUPPORTED_VERSION, phone.endError)
            assertTrue("$m", phone.session!!.versionMismatch)
            if (s.mtu == 247) {
                val v2 = V2Fixtures.x2.getJSONArray("vectors").let { a -> List(a.length()) { a.getJSONObject(it) } }
                    .single { it.getString("id") == "version_reset_v1_header" }
                assertEquals(v2.getJSONArray("frames").getJSONObject(0).getString("value_hex"), toHex(signal.value))
            }
        }
    }

    // ---- Formatting ---------------------------------------------------------------------------

    private fun counterOf(value: ByteArray): Long {
        var c = 0L
        for (k in 1..8) c = (c shl 8) or (value[k].toLong() and 0xff)
        return c
    }
}
