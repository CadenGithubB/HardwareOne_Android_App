package com.hardwareone.console.pipe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Firmware fixture **X1 v2** (`phone_pipe_v2_sessions.json`, SHA-256 pinned in [V2Fixtures]),
 * copied verbatim from hardwareone-idf `tools/ble_secure/fixtures/`: four complete encrypted
 * sessions at ATT MTU 64, 244, 247 and 517, written by the P4's production adapter
 * (`BLE_PhoneGatt.cpp`, the secure channel, `BLE_PhonePipeCore.h`, `BLE_PhonePipeConsoleCore.h`)
 * against a scripted phone, from the CCCD write to the phone's PAUSED reset: relay streams, the
 * console stream (slot 2) with every record type, LINK_STATE both ways and every console CLOSE
 * reason (the fixture's `script`, ten lines, pinned below).
 *
 * The acceptance gate (android-012 §2): every P4 value is replayed, at the fixture's own clock,
 * into Android's production classes wired as [PipeEngine] wires them ([V2Phone]), and Android's
 * values must equal the fixture phone's **byte for byte**, in order and interleaved with the P4's
 * exactly as the fixture interleaves them, none later than the fixture's. Android decides on its
 * own every frame the fixture's `phone_rules` give the phone (OPEN_OK for the console, CREDIT,
 * PONG, CLOSE_ACK, the LINK_STATE after its refusal with 16); what the phone's *application* does
 * is applied as input when the fixture's phone frame shows it ([applyApplication]: a relay TCP
 * connect, relay bytes and EOF, the console's COMMAND and BINARY records, CONSOLE_WANTED changes,
 * relay forwarding going off as an OPEN crosses it, and the lifecycle's pause), and checked
 * against the script ([expectedApplication]).
 *
 * The console's decoded events, per stream, must be exactly the records the fixture phone's
 * receiver completed (`console_records`), followed by each stream's end: the P4's CLOSE reason
 * (3, 1, 2, 4, 5) or the session's end. Android's entropy is the fixture's (phone private key and
 * secure nonce, then the pipe HELLO_ACK nonce); the PSK comes from the passphrase by [PipeSecret].
 */
class PipeFixtureX1V2SessionsTest {

    private class Replay(val mtu: Int, val frames: List<FxFrame>, val phone: V2Phone) {
        val mismatches = ArrayList<String>()
        val app = ArrayList<String>()
        val verdicts = LinkedHashMap<Int, PipeSession.Rx?>()
        val phoneFrames: List<FxFrame> get() = frames.filter { !it.fromP4 }
    }

    private companion object {
        /** Phone clock at the CCCD write: any elapsedRealtime-like value (0 means "not yet" to the engine). */
        const val BASE = 1_000_000L
        val MTUS = listOf(64, 244, 247, 517)

        val SCRIPT = listOf(
            "secure HELLO, HELLO_ACK, CONFIRM, CONFIRM_ACK; pipe HELLO (counter 1, seq 0, flags 1) and HELLO_ACK (flags 3)",
            "console stream 1: OPEN (limit 4096, port 1, type 4), OPEN_OK 4096, INFO (98 bytes); phone COMMAND status, P4 TEXT (26 bytes)",
            "relay stream 2: OPEN IPv4, OPEN_OK 1024; P4 queues 1100 relay bytes, a 1300-byte BLOB chain and its TEXT header at once: relay, relay, relay, then console",
            "P4 CARD and 600 bytes of MIRROR; phone BINARY (489 bytes); five idle seconds with the relay open: P4 PING, phone PONG",
            "phone sends 300 relay bytes and FIN 300; P4 CLOSE 0, phone CLOSE_ACK; relay stream 3: OPEN IPv6, OPEN_OK 1024, 40 bytes up, P4 CLOSE 1, phone CLOSE_ACK",
            "relay stream 4: OPEN DNS, phone OPEN_ERR 16 and LINK_STATE 2; phone COMMAND uptime, P4 TEXT",
            "P4 LINK_STATE 0, its last TEXT, then CLOSE 3 after drain; one second later LINK_STATE 1 and console stream 5",
            "phone COMMAND with MORE: P4 CLOSE 1; console stream 6 after 2 s: a 1500-byte TEXT chain cut by ABORT after one record; CLOSE 2 and console stream 7 at once",
            "phone LINK_STATE 0: P4 CLOSE 4; one second later phone LINK_STATE 2: console stream 8; CLOSE 5 and console stream 9 at once",
            "sixty idle seconds with only the console: no PING at 5 s, P4 PING at 60 s, phone PONG; phone RESET 18 (PAUSED) ends the session",
        )

        val PHONE_RULES = listOf(
            "reads every DATA byte at once and grants consumed + 4096 (relay and console alike), once that is at least 512 B past its last grant or 100 ms after it",
            "answers PING with PONG and the P4's CLOSE with CLOSE_ACK at once; PINGs after 5 s without a P4 frame while a relay stream it accepted is open (it never did here: the P4's RX went quiet first)",
            "sends queued control frames first, in order, then DATA round-robin within the P4's credit",
            "one notification at a time, at least 30 ms apart; the P4's writes complete 10 ms after submission",
            "answers a console OPEN with OPEN_OK at once and a relay OPEN after a 100 ms TCP connect; OPEN_ERR, FIN, LINK_STATE, RESET, COMMAND and BINARY are the script's",
        )

        /** What the phone's application does, in order, as [applyApplication] infers it (the script's input). */
        val expectedApplication = listOf(
            "command status", "connect 2", "binary 489", "tcp 2 300", "eof 2", "connect 3", "relay off 4", "command uptime",
            "raw COMMAND+MORE 5", "console wanted false", "console wanted true", "pause",
        )
    }

    private fun newPhone(mtu: Int): V2Phone =
        V2Phone(mtu, V2Fixtures.psk, hex(V2Fixtures.x1.getString("phone_private_key_hex")), V2Fixtures.random(), BASE, V2Fixtures.x1Targets())

    /** P4 values (not the CCCD write) before fixture frame [f]: where Android's matching value must fall. */
    private fun p4Before(frames: List<FxFrame>, f: FxFrame): Int = frames.count { it.fromP4 && it.kind != "cccd_enable" && it.i < f.i }

    /** The first phone frame for stream [id] after fixture frame [after]. */
    private fun phoneAnswer(frames: List<FxFrame>, after: FxFrame, id: Int): FxFrame? =
        frames.firstOrNull { !it.fromP4 && it.i > after.i && it.stream == id }

    /**
     * The application input a fixture phone frame implies, applied at that frame's time and
     * recorded in [Replay.app]: a relay OPEN_OK is the TCP connect completing; a run of phone DATA
     * frames on one stream is one TCP read (relay) or that stream's records (console: each COMMAND
     * and BINARY through the endpoint, whose encoding must be the fixture's bytes; a record no
     * encoder makes is written raw); FIN is the relay's EOF; a LINK_STATE carries the app's
     * CONSOLE_WANTED; the stream-0 RESET 18 is the lifecycle pausing the link. Frames Android
     * decides itself (CREDIT, PONG, CLOSE_ACK, the console's OPEN_OK, OPEN_ERR) imply nothing.
     */
    private fun applyApplication(r: Replay, f: FxFrame) {
        val p = r.phone
        val id = f.stream ?: return
        when (f.op) {
            "OPEN_OK" -> if (f.cls == "relay") {
                p.connect(id)
                r.app += "connect $id"
            }
            "DATA" -> {
                val phone = r.phoneFrames
                val k = phone.indexOf(f)
                if (k > 0 && phone[k - 1].op == "DATA" && phone[k - 1].stream == id) return
                val run = ByteArrayOutputStream()
                var j = k
                while (j < phone.size && phone[j].op == "DATA" && phone[j].stream == id) run.write(phone[j++].body!!)
                val bytes = run.toByteArray()
                if (f.cls == "relay") {
                    p.tcpRead(id, bytes)
                    r.app += "tcp $id ${bytes.size}"
                } else {
                    writeRecords(r, id, bytes)
                }
            }
            "FIN" -> {
                p.tcpEof(id)
                r.app += "eof $id"
            }
            "LINK_STATE" -> {
                val wanted = (f.body!![0].toInt() and PipeWire.PHONE_CONSOLE_WANTED) != 0
                if (wanted != p.consoleWanted) {
                    p.setConsoleWanted(wanted)
                    r.app += "console wanted $wanted"
                }
            }
            "RESET" -> if (id == 0 && u16(f.body!!, 0) == PipeError.PAUSED.code) {
                p.pause()
                r.app += "pause"
            }
        }
    }

    /** One console run: its records, each through the endpoint when Android's encoder makes it. */
    private fun writeRecords(r: Replay, id: Int, bytes: ByteArray) {
        val ep = r.phone.console
        var o = 0
        while (o < bytes.size) {
            val type = bytes[o].toInt() and 0xff
            val flags = bytes[o + 1].toInt() and 0xff
            val len = u16(bytes, o + 2)
            val record = bytes.copyOfRange(o, o + 4 + len)
            val payload = record.copyOfRange(4, record.size)
            when {
                type == ConsoleRecords.COMMAND && flags == 0 && ConsoleRecords.isValidCommand(payload) -> {
                    assertArrayEquals("COMMAND encoding", record, ConsoleRecords.encodeCommand(payload))
                    assertEquals(SendResult.OK, ep!!.sendCommand(payload))
                    r.app += "command ${String(payload, Charsets.US_ASCII)}"
                }
                type == ConsoleRecords.BINARY && flags == 0 && ConsoleRecords.isValidBinary(payload) -> {
                    assertArrayEquals("BINARY encoding", record, ConsoleRecords.encodeBinary(payload))
                    assertEquals(SendResult.OK, ep!!.sendBinary(payload))
                    r.app += "binary ${payload.size}"
                }
                else -> {
                    // The script's malformed record (COMMAND with MORE): no encoder makes it.
                    assertEquals(SendResult.OK, r.phone.consoleRaw(id, record))
                    r.app += "raw ${if (type == ConsoleRecords.COMMAND) "COMMAND" else "0x%02x".format(type)}${if (flags != 0) "+MORE" else ""} $id"
                }
            }
            o += 4 + len
        }
    }

    /**
     * The replay at the fixture's clock (phone clock = P4 clock + [BASE]): every P4 value at its
     * `t_ms`, each application input at its phone frame's `t_ms`, Android's timers in between.
     */
    private fun replay(mtu: Int): Replay {
        val frames = V2Fixtures.frames(V2Fixtures.x1Session(mtu))
        val r = Replay(mtu, frames, newPhone(mtu))
        val p = r.phone
        for (f in frames) {
            p.advanceTo(f.t + BASE)
            if (!f.fromP4) {
                applyApplication(r, f)
                continue
            }
            if (f.kind == "cccd_enable") {
                assertEquals("CCCD value", "0100", toHex(f.value))
                p.subscribe()
                continue
            }
            // Relay forwarding goes off as this OPEN crosses it, when the phone refuses it with 16:
            // just before the fragment that completes the OPEN (its LAST), so no send opportunity
            // falls between the switch and the OPEN.
            if (f.op == "OPEN" && f.cls == "relay" && (f.flags!! and PipeWire.LAST) != 0) {
                val answer = phoneAnswer(frames, f, f.stream!!)
                if (answer?.op == "OPEN_ERR" && u16(answer.body!!, 0) == PipeError.SERVICE_OFF.code) {
                    p.relayOffCrossing()
                    r.app += "relay off ${f.stream}"
                }
            }
            val (plain, verdict) = p.write(f.value)
            if (f.inner != null) {
                r.verdicts[f.i] = verdict
                assertArrayEquals("$f decrypts to the fixture's inner frame", f.inner, plain)
            }
            if (p.ended != null || (f.inner != null && verdict != PipeSession.Rx.ACCEPTED)) {
                r.mismatches += "MTU $mtu $f: Android refused it ($verdict, ${p.ended})"
                return r
            }
        }
        p.runFor(1_000)
        return r
    }

    /** The console events each stream's receiver must produce: X1's completed records, then the stream's end. */
    private fun expectedConsole(mtu: Int, frames: List<FxFrame>): Map<Int, List<String>> {
        val out = LinkedHashMap<Int, MutableList<String>>()
        val chains = HashMap<Int, Int>()
        val records = V2Fixtures.x1Session(mtu).getJSONArray("console_records").let { a -> List(a.length()) { a.getJSONObject(it) } }
        for (rec in records.filter { it.getString("dir") == "p4_to_phone" }) {
            assertEquals("${rec.getString("record")} verdict", "deliver", rec.getString("verdict"))
            val id = rec.getInt("stream")
            val list = out.getOrPut(id) { ArrayList() }
            val len = rec.getInt("len")
            val more = (rec.getInt("flags") and ConsoleRecords.MORE) != 0
            when (val type = rec.getString("record")) {
                "TEXT", "BLOB" -> {
                    val total = (chains[id] ?: 0) + len
                    if (more) chains[id] = total else {
                        chains.remove(id)
                        list += "$type $total"
                    }
                }
                "ABORT" -> {
                    chains.remove(id)
                    list += "ABORT"
                }
                else -> list += "$type $len"
            }
        }
        for (id in out.keys) {
            val close = frames.firstOrNull { it.fromP4 && it.op == "CLOSE" && it.stream == id }
            out.getValue(id) += "closed:${close?.let { u16(it.body!!, 0) }}"
        }
        return out
    }

    /** The whole acceptance for one MTU; returns the replay for the MTU-specific checks. */
    private fun assertByteForByte(mtu: Int): Replay {
        val r = replay(mtu)
        val p = r.phone
        val expected = r.phoneFrames
        assertEquals("MTU $mtu: Android refused a P4 value", emptyList<String>(), r.mismatches)
        val firstDiff = expected.indices.firstOrNull { it >= p.sent.size || !p.sent[it].value.contentEquals(expected[it].value) }
        assertEquals(
            "MTU $mtu: first phone value that differs (fixture ${firstDiff?.let { expected[it] }}, Android ${firstDiff?.let { p.sent.getOrNull(it)?.let { s -> describe(s) } }})",
            null, firstDiff,
        )
        assertEquals("MTU $mtu: Android sent exactly the fixture's phone values", expected.size, p.sent.size)
        assertEquals("MTU $mtu: phone values, in order", expected.map { toHex(it.value) }, p.sent.map { toHex(it.value) })
        // Interleaving: each Android value went out after exactly the P4 values the fixture puts before it.
        assertEquals("MTU $mtu: P4 values before each phone value", expected.map { p4Before(r.frames, it) }, p.sent.map { it.p4Before })
        // Never slower than the fixture's phone: Android answers at once or exactly as its model says.
        val late = expected.indices.filter { p.sent[it].at - BASE > expected[it].t }.map { expected[it] }
        assertEquals("MTU $mtu: Android values later than the fixture's", emptyList<FxFrame>(), late)
        // Each DATA value's decoded fields are its own value's (a fixture typo cannot hide).
        for ((k, f) in expected.withIndex()) {
            val inner = f.inner ?: continue
            assertArrayEquals("$f inner", inner, p.sent[k].inner)
            assertEquals("$f counter", f.counter, counterOf(p.sent[k].value))
            assertEquals("$f header", listOf(PipeWire.VERSION, f.op, f.stream, f.seq, f.body!!.size, f.flags, 0),
                listOf(inner[0].toInt(), PipeOp.of(inner[1].toInt() and 0xff)?.name, u16(inner, 2), u32(inner, 4), u16(inner, 8), inner[10].toInt() and 0xff, inner[11].toInt()))
        }
        assertEquals("every P4 DATA value accepted",
            r.frames.filter { it.fromP4 && it.inner != null }.associate { it.i to PipeSession.Rx.ACCEPTED }, r.verdicts)
        assertEquals("MTU $mtu: application input (script)", expectedApplication, r.app)

        // The console: every record the fixture phone completed, then each stream's end.
        assertEquals("MTU $mtu: console events by stream", expectedConsole(mtu, r.frames), p.consoleEvents)
        val ids = V2Fixtures.x1.getJSONObject("targets").getJSONObject("console").getJSONArray("streams").let { a -> List(a.length()) { a.getInt(it) } }
        assertEquals(ids, p.consoleEvents.keys.toList())
        assertEquals("handles published, then cleared, per console stream", ids.flatMap { listOf(it, null) }, p.published.map { it?.streamId })
        val info = V2Fixtures.x1.getString("info_utf8")
        for (id in ids) assertEquals("INFO of stream $id", ConsoleEvent.Info(info), p.consoleRaw.getValue(id).first())

        // Relay: the P4's bytes reached the relay sockets in order; three relay targets were judged.
        fun p4Bytes(id: Int) = ByteArrayOutputStream().also { o -> r.frames.filter { it.fromP4 && it.op == "DATA" && it.stream == id }.forEach { o.write(it.body!!) } }.toByteArray()
        assertEquals(1100, p4Bytes(2).size)
        assertArrayEquals(p4Bytes(2), p.relay.getValue(2).toByteArray())
        assertArrayEquals(p4Bytes(3), p.relay.getValue(3).toByteArray())
        assertEquals(40, p.relay.getValue(3).size())
        assertEquals("relay OPENs judged by admit", 3, p.admitted.size)
        assertEquals(V2Fixtures.x1Targets(), p.admitted.take(2))

        // The end: the phone's PAUSED reset, which the P4 took as an ordinary peer reset.
        val end = V2Fixtures.x1Session(mtu).getJSONObject("p4_end")
        assertEquals(listOf("Paused", true, false, false), listOf(end.getString("error"), end.getBoolean("peer_reset"), end.getBoolean("auth_cooldown"), end.getBoolean("strike")))
        assertEquals("paused", p.ended)
        assertEquals(PipeError.PAUSED, p.endError)
        val last = p.sent.last().inner!!
        assertEquals("the last value: stream-0 RESET 18", listOf(2, PipeOp.RESET.code, 0, 2, PipeWire.FIRST or PipeWire.LAST, PipeError.PAUSED.code),
            listOf(last[0].toInt(), last[1].toInt() and 0xff, u16(last, 2), u16(last, 8), last[10].toInt(), u16(last, 12)))
        assertNull("no console left", p.console)
        assertEquals("RNG draws: secure nonce, HELLO_ACK nonce (Android never PINGs here)", 2, p.random.calls)
        return r
    }

    // ---- Tests ------------------------------------------------------------------------------

    /**
     * The resource is the firmware file byte for byte, its top-level v2 fields are firmware-009
     * §5.1's, its sizing is the stage-4 rule, and every inner frame in it carries header byte 2.
     */
    @Test
    fun x1v2IsTheFirmwareFileAndSpeaksInnerVersion2() {
        val x = V2Fixtures.x1
        assertEquals(listOf(2, 3, 1, 3), listOf(x.getInt("inner_version"), x.getInt("max_streams"), x.getInt("p4_flags"), x.getInt("phone_flags")))
        assertEquals(PipeWire.VERSION, x.getInt("inner_version"))
        assertEquals(PipeWire.MAX_STREAMS, x.getInt("max_streams"))
        assertEquals(PipeWire.P4_CONSOLE_OFFERED, x.getJSONObject("flags").getJSONObject("p4").getInt("CONSOLE_OFFERED"))
        assertEquals(PipeWire.PHONE_RELAY_ON, x.getJSONObject("flags").getJSONObject("phone").getInt("RELAY_ON"))
        assertEquals(PipeWire.PHONE_CONSOLE_WANTED, x.getJSONObject("flags").getJSONObject("phone").getInt("CONSOLE_WANTED"))
        assertEquals("{\"v\":1,\"fw\":\"0.0.0-fixture\",\"model\":\"HardwareOne\",\"line\":511,\"bin\":489,\"auth\":true,\"resume\":false}", x.getString("info_utf8"))
        assertEquals(MTUS, x.getJSONArray("sessions").let { a -> List(a.length()) { a.getJSONObject(it).getInt("att_mtu") } })
        for (mtu in MTUS) {
            val s = V2Fixtures.x1Session(mtu)
            assertEquals("V at $mtu", PipeWire.valueLimit(mtu), s.getInt("value_limit"))
            assertEquals("P at $mtu", PipeWire.frameLimit(mtu), s.getInt("inner_capacity"))
            assertEquals("DATA body at $mtu", PipeWire.frameLimit(mtu) - PipeWire.HEADER, s.getInt("max_data_body"))
            val frames = V2Fixtures.frames(s)
            assertEquals(frames.indices.toList(), frames.map { it.i })
            assertEquals(listOf("write_request") + List(frames.count { it.fromP4 } - 1) { "write_cmd" }, frames.filter { it.fromP4 }.map { it.att })
            assertTrue(frames.filter { !it.fromP4 }.all { it.att == "notify" })
            for (f in frames.filter { it.inner != null }) {
                assertEquals("$f header byte", PipeWire.VERSION, f.inner!![0].toInt())
                assertEquals("$f size", f.inner.size + PipeWire.SECURE_OVERHEAD, f.value.size)
                assertEquals("$f counter", f.counter, counterOf(f.value))
            }
        }
        // Same synthetic keys as the v1 golden (the outer channel is unchanged).
        for (name in listOf("psk_hex", "phone_private_key_hex", "phone_public_key_hex", "device_private_key_hex", "device_public_key_hex",
            "phone_nonce_hex", "device_nonce_hex", "shared_secret_hex", "phone_to_p4_key_hex", "p4_to_phone_key_hex")) {
            assertEquals(name, V2Fixtures.goldenV1.getString(name), x.getString(name))
        }
        assertEquals(x.getString("psk_hex"), toHex(V2Fixtures.psk))
    }

    /** The script and the documented phone rules are pinned word for word: a regenerated fixture is reviewed here. */
    @Test
    fun x1v2ScriptAndPhoneRulesAreTheReviewedOnes() {
        assertEquals(SCRIPT, V2Fixtures.strings(V2Fixtures.x1.getJSONArray("script")))
        assertEquals(PHONE_RULES, V2Fixtures.strings(V2Fixtures.x1.getJSONArray("phone_rules")))
        // The rules' numbers are Android's constants.
        assertEquals(4096L, PipeWire.CONSOLE_LIMIT)
        assertEquals(1024L, PipeWire.INITIAL_LIMIT)
        assertEquals(512L, PipeWire.CREDIT_COALESCE_BYTES)
        assertEquals(100L, PipeWire.CREDIT_COALESCE_MS)
        assertEquals(5_000L, PipeWire.PING_IDLE_MS)
        assertEquals(30L, PipeEngine.NOTIFY_INTERVAL_MS)
    }

    /** MTU 64 (V 61, P 36, DATA body 24): the smallest link; every value byte for byte. */
    @Test
    fun mtu64SessionIsByteForByte() {
        assertByteForByte(64)
    }

    /** MTU 244 (V 241, P 216), the P4's G2-mode request: every value byte for byte. */
    @Test
    fun mtu244SessionIsByteForByte() {
        assertByteForByte(244)
    }

    /**
     * MTU 247 (V 244, P 219): every value byte for byte, and its handshake and first DATA values in
     * both directions are the v2 handshake golden's (`phone_secure_channel_v1_pipe_v2_vectors.json`).
     */
    @Test
    fun mtu247SessionIsByteForByteAndStartsWithTheV2Golden() {
        val r = assertByteForByte(247)
        val g = V2Fixtures.golden
        val sent = r.phone.sent
        val f = r.frames
        assertEquals(g.getInt("att_mtu"), 247)
        assertEquals(g.getString("hello_hex"), toHex(sent[0].value))
        assertEquals(g.getString("hello_ack_hex"), toHex(f[2].value))
        assertEquals(g.getString("confirm_hex"), toHex(sent[1].value))
        assertEquals(g.getString("confirm_ack_hex"), toHex(f[4].value))
        assertEquals(g.getString("p4_to_phone_data_hex"), toHex(f[5].value))
        assertEquals(g.getString("p4_to_phone_plaintext_hello_hex"), toHex(f[5].inner!!))
        assertEquals(g.getString("phone_to_p4_data_hex"), toHex(sent[2].value))
        assertEquals(g.getString("phone_to_p4_plaintext_hello_ack_hex"), toHex(sent[2].inner!!))
        assertEquals(g.getLong("data_counter_each_direction"), counterOf(sent[2].value))
    }

    /** MTU 517 (V 512, P 487), the P4's standalone request: every value byte for byte. */
    @Test
    fun mtu517SessionIsByteForByte() {
        assertByteForByte(517)
    }

    /**
     * The X1 frames Android decides alone carry its rules' numbers at every MTU: OPEN_OK 4096 for
     * the console at once and 1024 for a relay, the CREDIT 4096 right after a relay OPEN_OK
     * (erratum 5), OPEN_ERR 16 followed by LINK_STATE 2 (§6.2 #3), and a CLOSE_ACK for each of the
     * P4's six CLOSE reasons in X1 (relay 0 and 1; console 1 to 5).
     */
    @Test
    fun androidsOwnFramesCarryItsRules() {
        for (mtu in MTUS) {
            val frames = V2Fixtures.frames(V2Fixtures.x1Session(mtu))
            val phone = frames.filter { !it.fromP4 }
            fun limit(f: FxFrame) = u32(f.body!!, 0)
            assertEquals(listOf(4096L), phone.filter { it.op == "OPEN_OK" && it.cls == "console" }.map(::limit).distinct())
            assertEquals(listOf(1024L, 1024L), phone.filter { it.op == "OPEN_OK" && it.cls == "relay" }.map(::limit))
            for (ok in phone.filter { it.op == "OPEN_OK" && it.cls == "relay" }) {
                assertEquals("$mtu: CREDIT 4096 right after the relay OPEN_OK", listOf("CREDIT", 4096L), phone[phone.indexOf(ok) + 1].let { listOf(it.op, limit(it)) })
            }
            val err = phone.single { it.op == "OPEN_ERR" }
            assertEquals(listOf(4, 16), listOf(err.stream, u16(err.body!!, 0)))
            assertEquals(listOf("LINK_STATE", 2L), phone[phone.indexOf(err) + 1].let { listOf(it.op, limit(it)) })
            val closes = frames.filter { it.fromP4 && it.op == "CLOSE" }
            assertEquals(listOf(0, 1, 3, 1, 2, 4, 5), closes.map { u16(it.body!!, 0) })
            assertEquals(closes.map { it.stream }, phone.filter { it.op == "CLOSE_ACK" }.map { it.stream })
        }
    }

    private fun describe(s: V2Phone.Sent): String {
        val inner = s.inner ?: return "${s.value.size} B handshake value"
        val op = PipeOp.of(inner[1].toInt() and 0xff)?.name ?: "op 0x%02x".format(inner[1].toInt() and 0xff)
        return "$op s${u16(inner, 2)} seq ${u32(inner, 4)} body ${toHex(inner.copyOfRange(12, inner.size)).take(32)} @${s.at - BASE}ms"
    }
}
