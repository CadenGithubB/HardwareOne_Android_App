package com.hardwareone.console.pipe

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Firmware fixture X4, `phone_console_v2_records.json` (copied verbatim from hardwareone-idf
 * `tools/ble_secure/fixtures/`, SHA-256 checked): console record vectors and the pairing-code
 * vectors, every one consumed here.
 *
 *  - `p4_to_phone` record vectors: the stream goes through Android's [PipeRecords.Assembler] in
 *    every split (whole, byte by byte, and at every record boundary); its deliveries, verdict,
 *    fault, skipped and ignored counts must be the fixture's, and the per-record verdicts of
 *    [PipeRecords.PhoneReceiver] the fixture's `records`. A malformed stream is what the phone
 *    answers with stream RESET 1 (checked through [PipeConsole] and [PipeSession]).
 *  - `phone_to_p4` record vectors: the P4's production verdicts on phone bytes. Android's builders
 *    ([PipeRecords.command] / [PipeRecords.binary]) reproduce every accepted record byte for byte
 *    and refuse to build every malformed one; the P4-side [PipeRecords.scan] gives the fixture's
 *    verdict and fault for each record.
 *  - `code_vectors` (535): [PipePairCode] accepts exactly the fixture's codes with its canonical and
 *    display forms and refusal reasons, [PipeSecret.normalize] stores the canonical bytes, and the
 *    PSK of every accepted code is the fixture's.
 */
class PipeFixtureX4RecordsTest {

    private class Vector(val o: JSONObject) {
        val id: String = o.getString("id")
        val direction: String = o.getString("direction")
        val stream: ByteArray = hex(o.getString("stream_hex"))
        val verdict: String = o.getString("verdict")
        val fault: String = o.getString("fault")
        val faultOffset: Int = o.getInt("fault_offset")
        val action: String = o.getString("receiver_action")
        val skipped: Int = o.getInt("skipped")
        val ignored: Int = o.getInt("ignored")
        val deliveries: List<Pair<String, String>> = o.getJSONArray("deliveries").let { a ->
            List(a.length()) { a.getJSONObject(it).let { d -> d.getString("kind") to d.getString("hex") } }
        }
        val records: List<JSONObject> = o.getJSONArray("records").let { a -> List(a.length()) { a.getJSONObject(it) } }
    }

    private companion object {
        const val SHA256 = "781868582f5e876795d6d20fac35d1682cf84c17f3e35048aa2a7b3694a65f2e"
        val vectors: List<Vector> by lazy { X4.json.getJSONArray("vectors").let { a -> List(a.length()) { Vector(a.getJSONObject(it)) } } }
        val codes: List<JSONObject> by lazy { X4.json.getJSONArray("code_vectors").let { a -> List(a.length()) { a.getJSONObject(it) } } }
    }

    private class Fed(val deliveries: List<Pair<String, String>>, val ok: Boolean, val a: PipeRecords.Assembler)

    private fun feed(stream: ByteArray, cuts: List<Int>): Fed {
        val a = PipeRecords.Assembler()
        val out = ArrayList<Pair<String, String>>()
        var ok = true
        var at = 0
        for (cut in cuts + stream.size) {
            if (cut <= at) continue
            ok = a.feed(stream, at, cut - at) { d -> out += d.kind.wire to toHex(d.data) } && ok
            at = cut
        }
        return Fed(out, ok, a)
    }

    @Test
    fun x4IsTheFirmwareFileWithTheCoreConstants() {
        assertEquals(SHA256, X4.sha256)
        val types = X4.json.getJSONObject("types")
        assertEquals(
            listOf(PipeRecords.INFO, PipeRecords.TEXT, PipeRecords.BLOB, PipeRecords.CARD, PipeRecords.MIRROR, PipeRecords.ABORT, PipeRecords.TICKET,
                PipeRecords.COMMAND, PipeRecords.BINARY, PipeRecords.RESUME),
            listOf("INFO", "TEXT", "BLOB", "CARD", "MIRROR", "ABORT", "TICKET", "COMMAND", "BINARY", "RESUME").map { types.getInt(it) },
        )
        val l = X4.json.getJSONObject("limits")
        assertEquals(
            listOf(PipeRecords.PAYLOAD_MAX, PipeRecords.CHAIN_MAX, PipeRecords.INFO_MAX, PipeRecords.TEXT_MAX, PipeRecords.CARD_MAX, PipeRecords.MIRROR_MAX,
                PipeRecords.COMMAND_MAX, PipeRecords.BINARY_MIN, PipeRecords.BINARY_MAX, PipeRecords.UNKNOWN_MAX),
            listOf("payload", "chain", "info", "text", "card", "mirror", "command", "binary_min", "binary_max", "unknown").map { l.getInt(it) },
        )
        assertEquals(X4.json.getString("binary_prefix_hex"), toHex(PipeRecords.otaMagic))
        val code = X4.json.getJSONObject("code")
        assertEquals(PipePairCode.ALPHABET, code.getString("alphabet"))
        assertEquals(PipePairCode.SYMBOLS, code.getInt("symbols"))
        assertEquals(73, vectors.size)
        assertEquals(535, codes.size)
    }

    /** Every P4 → phone stream, in every split, gives the fixture's deliveries and verdict. */
    @Test
    fun p4ToPhoneVectorsThroughTheAssembler() {
        var n = 0
        for (v in vectors.filter { it.direction == "p4_to_phone" }) {
            val boundaries = v.records.map { it.getInt("offset") }
            val splits = listOf(emptyList(), (1 until v.stream.size).toList(), boundaries, boundaries.map { it + 1 }, boundaries.map { it + 3 })
            for (cuts in splits) {
                val r = feed(v.stream, cuts)
                assertEquals("${v.id} deliveries ($cuts)", v.deliveries, r.deliveries)
                assertEquals("${v.id} verdict", v.verdict == "ok", r.ok)
                assertEquals("${v.id} fault", v.fault, r.a.malformed?.wire ?: "none")
                assertEquals("${v.id} fault offset", v.faultOffset.toLong(), r.a.malformedAt)
                assertEquals("${v.id} skipped", v.skipped, r.a.skipped)
                assertEquals("${v.id} ignored", v.ignored, r.a.ignored)
            }
            assertEquals(if (v.verdict == "ok") "none" else "stream_reset_1", v.action)
            // The receiver's own verdict on each record the fixture lists.
            val rx = PipeRecords.PhoneReceiver()
            for (rec in v.records) {
                val off = rec.getInt("offset")
                val s = rx.next(v.stream, off, v.stream.size - off)
                assertEquals("${v.id} @$off verdict", rec.getString("verdict"), s.verdict.wire)
                assertEquals("${v.id} @$off fault", rec.getString("fault"), s.fault.wire)
                assertEquals("${v.id} @$off type", rec.getString("type"), PipeRecords.typeName(s.header!!.type))
                assertEquals(rec.getInt("len"), s.header.len)
                assertEquals(rec.getInt("flags"), s.header.flags)
            }
            n++
        }
        assertEquals(51, n)
    }

    /** The same streams through the console endpoint: events, INFO and the RESET 1 on a malformed record. */
    @Test
    fun p4ToPhoneVectorsThroughTheConsoleEndpoint() {
        for (v in vectors.filter { it.direction == "p4_to_phone" }) {
            val console = PipeConsole()
            console.onConsoleOpen(7)
            val ok = console.onConsoleBytes(v.stream, 0, v.stream.size)
            assertEquals(v.id, v.verdict == "ok", ok)
            val info = v.deliveries.firstOrNull { it.first == "info" }
            assertEquals(v.id, info?.second, console.info.value?.raw?.toByteArray(Charsets.UTF_8)?.let(::toHex))
            // Through a session: the malformed record is answered with stream RESET 1 at once.
            val rig = PipeRig(console = console, consoleWanted = true)
            rig.hello()
            assertEquals(PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.OPEN, 1, consoleOpenBody()))
            drain(rig.session)
            val frames = ArrayList<WireFrame>()
            for (chunk in v.stream.toList().chunked(400)) {
                assertEquals(v.id, PipeSession.Rx.ACCEPTED, rig.device.send(rig.session, Op.DATA, 1, chunk.toByteArray()))
                frames += drain(rig.session) // CREDIT (consumed + 4096) keeps the window open
            }
            val out = messagesOf(frames)
            if (v.verdict == "ok") {
                assertTrue(v.id, out.none { it.op == Op.RESET })
                assertEquals(rig.session.consoleId, 1)
            } else {
                assertEquals(v.id, listOf(Triple(Op.RESET, 1, "0100")), out.filter { it.op == Op.RESET }.map { Triple(it.op, it.id, toHex(it.body)) })
                assertEquals(0, rig.session.consoleId)
                assertEquals(PipeSession.State.READY, rig.session.state)
            }
        }
    }

    /** Phone → P4: the builders make every accepted record exactly and refuse every malformed one. */
    @Test
    fun phoneToP4VectorsAndTheBuilders() {
        var n = 0
        for (v in vectors.filter { it.direction == "phone_to_p4" }) {
            // The P4's verdict on each record, with the P4-side scan.
            var at = 0
            for (rec in v.records) {
                val off = rec.getInt("offset")
                assertEquals(at, off)
                val s = PipeRecords.scan(PipeRecords.Side.P4, v.stream, off, v.stream.size - off)
                assertEquals("${v.id} verdict", rec.getString("verdict"), s.verdict.wire)
                assertEquals("${v.id} fault", rec.getString("fault"), s.fault.wire)
                at += s.size
            }
            assertEquals(if (v.verdict == "ok") "none" else "close_1", v.action)
            if (v.verdict == "ok") {
                // Every delivered record rebuilt by Android's builder, byte for byte; skipped ones are
                // types the phone never sends (RESUME, unknown).
                val rebuilt = v.records.filter { it.getString("verdict") == "deliver" }.map { rec ->
                    val payload = hex(rec.getString("payload_hex"))
                    when (rec.getString("type")) {
                        "COMMAND" -> PipeRecords.command(payload)
                        "BINARY" -> PipeRecords.binary(payload)
                        else -> throw AssertionError("${v.id}: ${rec.getString("type")}")
                    }
                }
                val delivered = v.records.filter { it.getString("verdict") == "deliver" }.map { rec ->
                    v.stream.copyOfRange(rec.getInt("offset"), rec.getInt("offset") + 4 + rec.getInt("len"))
                }
                assertEquals(v.id, delivered.map(::toHex), rebuilt.map(::toHex))
                assertEquals(v.id, v.deliveries.map { it.second }, rebuilt.map { toHex(it.copyOfRange(4, it.size)) })
            } else {
                // The malformed record: Android's builders never make it.
                val rec = v.records.last()
                val payload = hex(rec.getString("payload_hex"))
                val type = rec.getInt("code")
                val flags = rec.getInt("flags")
                val built: ByteArray? = when (type) {
                    PipeRecords.COMMAND -> runCatching { PipeRecords.command(payload) }.getOrNull()
                    PipeRecords.BINARY -> runCatching { PipeRecords.binary(payload) }.getOrNull()
                    else -> null // the phone has no builder for other types
                }
                val theirs = v.stream.copyOfRange(rec.getInt("offset"), v.stream.size)
                assertTrue("${v.id}: Android built the malformed record", built == null || flags != 0 || !theirs.contentEquals(built))
                if (built != null) assertEquals("${v.id}: builders set no flags", 0, built[1].toInt())
            }
            n++
        }
        assertEquals(22, n)
        // The builders' own bounds.
        assertTrue(runCatching { PipeRecords.command(ByteArray(0)) }.isFailure)
        assertTrue(runCatching { PipeRecords.command("a\nb") }.isFailure)
        assertTrue(runCatching { PipeRecords.command(ByteArray(512) { 'a'.code.toByte() }) }.isFailure)
        assertTrue(runCatching { PipeRecords.binary(ByteArray(13)) }.isFailure)
        assertEquals(PipeRecords.BINARY_MAX + 4, PipeRecords.binary(PipeRecords.otaFrame(0, ByteArray(PipeRecords.OTA_CHUNK_MAX))).size)
        assertTrue(runCatching { PipeRecords.otaFrame(0, ByteArray(PipeRecords.OTA_CHUNK_MAX + 1)) }.isFailure)
        assertEquals("004857314f54410100000102", toHex(PipeRecords.otaFrame(0x102, ByteArray(1)).copyOf(12)))
    }

    /** Every code vector: acceptance, canonical and display forms, refusal reason, stored bytes and PSK. */
    @Test
    fun pairingCodeVectors() {
        var accepted = 0
        for (c in codes) {
            val id = c.getString("id")
            val input = hex(c.getString("input_hex"))
            val ok = c.getBoolean("accepted")
            assertEquals(id, ok, PipePairCode.isCode(input))
            if (ok) {
                val canonical = PipePairCode.canonical(input)!!
                assertEquals(id, c.getString("canonical"), String(canonical, Charsets.US_ASCII))
                assertEquals(id, c.getString("normalised_hex"), toHex(canonical))
                assertEquals(id, c.getString("display"), PipePairCode.display(canonical))
                assertTrue(PipePairCode.isCanonical(canonical))
                assertEquals(PipePairCode.DISPLAY_LENGTH, PipePairCode.display(canonical).length)
                assertNull(PipePairCode.diagnose(input))
                accepted++
            } else {
                assertNull(id, PipePairCode.canonical(input))
                assertEquals(id, c.getString("reason"), PipePairCode.diagnose(input)?.wire)
                assertTrue(c.isNull("canonical") && c.isNull("psk_hex"))
            }
        }
        assertEquals(14, accepted)
    }

    /**
     * What Android stores and derives for each accepted code, as typed: the canonical bytes and the
     * fixture's PSK (100k PBKDF2 rounds each, so only the accepted vectors). A refused input stays
     * an ordinary passphrase: it is stored as typed when it passes the passphrase rules.
     */
    @Test
    fun pairingCodesThroughTheSecretEntry() {
        for (c in codes) {
            val input = hex(c.getString("input_hex"))
            val text = String(input, Charsets.UTF_8)
            // Only inputs that are valid UTF-8 can be typed into the app.
            if (!String(text.toByteArray(Charsets.UTF_8), Charsets.UTF_8).toByteArray(Charsets.UTF_8).contentEquals(input)) continue
            val r = PipeSecret.normalize(text)
            if (c.getBoolean("accepted")) {
                val okResult = r as? PipeSecret.Result.Ok ?: throw AssertionError("${c.getString("id")}: ${(r as PipeSecret.Result.Invalid).reason}")
                assertEquals(PipeSecret.Kind.CODE, okResult.kind)
                assertEquals(c.getString("normalised_hex"), toHex(okResult.bytes))
                assertEquals(PipeSecret.Kind.CODE, PipeSecret.kindOf(okResult.bytes))
                assertEquals(c.getString("psk_hex"), toHex(PipeSecret.derivePsk(okResult.bytes)))
            } else if (r is PipeSecret.Result.Ok) {
                assertEquals(PipeSecret.Kind.PASSPHRASE, r.kind)
                assertFalse(PipePairCode.isCanonical(r.bytes))
            }
        }
    }

    /** The check symbol catches every single wrong symbol and every swap of two different symbols. */
    @Test
    fun checkSymbolCatchesSingleErrorsAndSwaps() {
        val base = "0123456789ABCDE"
        val code = PipePairCode.fromValues(IntArray(15) { PipePairCode.ALPHABET.indexOf(base[it]) })
        assertTrue(PipePairCode.isCode(code.toByteArray()))
        for (i in 0 until 16) for (sym in PipePairCode.ALPHABET) {
            if (sym == code[i]) continue
            val wrong = code.toCharArray().also { it[i] = sym }.concatToString()
            assertFalse(wrong, PipePairCode.isCode(wrong.toByteArray()))
        }
        for (i in 0 until 16) for (j in i + 1 until 16) {
            if (code[i] == code[j]) continue
            val swapped = code.toCharArray().also { it[i] = code[j]; it[j] = code[i] }.concatToString()
            assertFalse(swapped, PipePairCode.isCode(swapped.toByteArray()))
        }
        // Forgiving entry: case, dashes, spaces, I/L/O aliases, outer whitespace.
        val display = PipePairCode.display(code.toByteArray())
        val shapes = listOf(display.lowercase(), " \t$display\n", display.replace("-", " "), display.replace('1', 'I'), display.replace('1', 'l'), display.replace('0', 'O'))
        for (s in shapes) assertArrayEquals(s, code.toByteArray(), PipePairCode.canonical(s.toByteArray()))
        assertNull(PipePairCode.canonical(display.replace('-', '_').toByteArray()))
    }
}
