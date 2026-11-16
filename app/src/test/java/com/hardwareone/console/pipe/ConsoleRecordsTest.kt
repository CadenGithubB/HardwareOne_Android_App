package com.hardwareone.console.pipe

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Phone link v2 fixture X4, the console records (hardwareone-idf
 * `tools/ble_secure/fixtures/phone_console_v2_records.json`, generated from the production
 * `BLE_PhonePipeConsoleCore.h`, copied verbatim to `src/test/resources/pipe/`, SHA-256 pinned
 * below), against [ConsoleRecords] and [ConsoleReceiver] (firmware-009 §5.2 and errata 1–4).
 *
 * Every record vector runs:
 *  - **p4_to_phone** (the P4's production output, and the contract vectors the P4 never writes):
 *    `stream_hex` goes through a fresh [ConsoleReceiver] whole, one byte at a time, in the DATA
 *    payload sizes of MTU 64, 247 and 517, and in seeded random splits. Each must hand on exactly
 *    `deliveries` in order, count `skipped` and `ignored`, and end in `verdict`: for a malformed
 *    stream [ConsoleMalformed] names `fault` (the phone's `stream_reset_1`), fed byte by byte it
 *    fires on the byte that completes the header at `fault_offset`, it latches until
 *    [ConsoleReceiver.reset], and after the reset the receiver replays the vector the same way.
 *  - **phone_to_p4** (the P4's production verdict on phone bytes): every record the P4 delivers is
 *    exactly what [ConsoleRecords.encodeCommand] / [ConsoleRecords.encodeBinary] write for its
 *    payload, and no record the P4 refuses (`close_1`) can come out of the phone's encoders.
 *  - The listing itself: each record's header, payload and offset are where the stream has them.
 *
 * Fixture-wide cases pin the file, its type and limit tables, the BINARY prefix, the rule text and
 * the INFO format. Contract cases cover rules no vector separates (errata 1 and 3 before INFO,
 * UTF-8 split inside a chain, latching, the events handed on with a fault, the encoders' bounds,
 * content-free toString). Expected values come from the fixture or from rules written out here.
 * Synthetic content only.
 */
@RunWith(Parameterized::class)
class ConsoleRecordsTest(
    @Suppress("unused") private val case: String,
    private val check: () -> Unit,
) {
    /** Runs one case: a fixture-wide claim, a contract rule, or one X4 record vector. */
    @Test
    fun holds() = check()

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> {
            val c = ConsoleRecordsCases
            val named = listOf<Pair<String, () -> Unit>>(
                "file: verbatim firmware copy" to c::fileIsTheFirmwareCopy,
                "file: the 73 record vectors" to c::fileListsTheRecordVectors,
                "file: types, limits and BINARY prefix" to c::fileTablesMatchTheCodec,
                "file: record header and rules text" to c::fileStatesTheRules,
                "file: every phone-side fault is exercised" to c::fileExercisesEveryPhoneFault,
                "file: INFO format" to c::infoRecordsCarryTheDocumentedJson,
                "contract: unknown and TICKET before INFO are skipped (erratum 1)" to c::skippedTypesBeforeInfo,
                "contract: ABORT before INFO is info-order (erratum 1)" to c::abortBeforeInfoIsInfoOrder,
                "contract: a bad first record reports its header fault (erratum 3)" to c::badFirstRecordReportsItsHeaderFault,
                "contract: header faults in the firmware's order" to c::headerFaultsInTheFirmwaresOrder,
                "contract: UTF-8 is decoded per chain" to c::utf8IsDecodedPerChain,
                "contract: chains up to the cap in any record sizes" to c::chainsUpToTheCapInAnySizes,
                "contract: a fault shows when its header completes" to c::faultShowsWhenItsHeaderCompletes,
                "contract: a fault latches until reset" to c::faultLatchesUntilReset,
                "contract: events before a fault come with it" to c::eventsBeforeAFaultComeWithIt,
                "contract: reset drops an open chain" to c::resetDropsAnOpenChain,
                "contract: feed honours off and len" to c::feedHonoursItsRange,
                "contract: encodeCommand bounds and the line-feed rule" to c::encodeCommandBounds,
                "contract: encodeBinary bounds and prefix" to c::encodeBinaryBounds,
                "contract: events show no content" to c::eventsShowNoContent,
            )
            return named.map { arrayOf<Any>(it.first, it.second) } +
                ConsoleFixtureX4.recordVectors.map { v ->
                    arrayOf<Any>("${v.direction} ${v.id}", { ConsoleRecordsCases.checkVector(v) })
                }
        }
    }
}

// ---- Fixture -------------------------------------------------------------------------------------

/** X4, shared with [PipeCodeTest]. Every field is read strictly (a missing or mistyped field throws). */
internal object ConsoleFixtureX4 {
    const val RESOURCE = "/pipe/phone_console_v2_records.json"

    /** firmware-009 §3. */
    const val FIRMWARE_SHA256 = "781868582f5e876795d6d20fac35d1682cf84c17f3e35048aa2a7b3694a65f2e"

    val bytes: ByteArray by lazy {
        val stream = ConsoleRecords::class.java.getResourceAsStream(RESOURCE)
            ?: throw AssertionError("missing test resource $RESOURCE")
        stream.use { it.readBytes() }
    }

    val json: JSONObject by lazy { JSONObject(String(bytes, Charsets.UTF_8)) }

    val recordVectors: List<ConsoleX4Vector> by lazy {
        val array = json.getJSONArray("vectors")
        List(array.length()) { ConsoleX4Vector(array.getJSONObject(it)) }
    }

    val codeVectors: List<ConsoleX4Code> by lazy {
        val array = json.getJSONArray("code_vectors")
        List(array.length()) { ConsoleX4Code(array.getJSONObject(it)) }
    }

    fun sha256(): String = hexOf(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun strings(key: String): List<String> = json.getJSONArray(key).let { a: JSONArray -> List(a.length()) { a.getString(it) } }

    fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0) { "odd hex length" }
        return ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun nullableString(json: JSONObject, key: String): String? = if (json.isNull(key)) null else json.getString(key)
}

internal class ConsoleX4Record(json: JSONObject) {
    val offset: Int = json.getInt("offset")
    val type: String = json.getString("type")
    val code: Int = json.getInt("code")
    val flags: Int = json.getInt("flags")
    val len: Int = json.getInt("len")
    val payloadHex: String = json.getString("payload_hex")
    val verdict: String = json.getString("verdict")
    val fault: String = json.getString("fault")
}

internal class ConsoleX4Delivery(json: JSONObject) {
    val kind: String = json.getString("kind")
    val hex: String = json.getString("hex")
    val utf8: String? = ConsoleFixtureX4.nullableString(json, "utf8")
}

internal class ConsoleX4Vector(json: JSONObject) {
    val id: String = json.getString("id")
    val direction: String = json.getString("direction")
    val source: String = json.getString("source")
    val description: String = json.getString("description")
    val streamHex: String = json.getString("stream_hex")
    val records: List<ConsoleX4Record> = json.getJSONArray("records").let { a -> List(a.length()) { ConsoleX4Record(a.getJSONObject(it)) } }
    val deliveries: List<ConsoleX4Delivery> = json.getJSONArray("deliveries").let { a -> List(a.length()) { ConsoleX4Delivery(a.getJSONObject(it)) } }
    val verdict: String = json.getString("verdict")
    val fault: String = json.getString("fault")
    val faultOffset: Int = json.getInt("fault_offset")
    val receiverAction: String = json.getString("receiver_action")
    val skipped: Int = json.getInt("skipped")
    val ignored: Int = json.getInt("ignored")

    val stream: ByteArray get() = ConsoleFixtureX4.unhex(streamHex)
    val malformed: Boolean get() = verdict == "malformed"

    fun say(what: String) = "$id: $what"
}

internal class ConsoleX4Code(json: JSONObject) {
    val id: String = json.getString("id")
    val inputHex: String = json.getString("input_hex")
    val inputUtf8: String = json.getString("input_utf8")
    val accepted: Boolean = json.getBoolean("accepted")
    val canonical: String? = ConsoleFixtureX4.nullableString(json, "canonical")
    val display: String? = ConsoleFixtureX4.nullableString(json, "display")
    val normalisedHex: String? = ConsoleFixtureX4.nullableString(json, "normalised_hex")
    val pskHex: String? = ConsoleFixtureX4.nullableString(json, "psk_hex")
    val reason: String = json.getString("reason")

    fun say(what: String) = "$id: $what"
}

// ---- Cases ---------------------------------------------------------------------------------------

private object ConsoleRecordsCases {
    private val x4 = ConsoleFixtureX4
    private fun unhex(text: String) = ConsoleFixtureX4.unhex(text)
    private fun hexOf(bytes: ByteArray) = ConsoleFixtureX4.hexOf(bytes)

    /** The faults a phone-side receiver can report (hw1rec faultName; magic is P4-only). */
    private val PHONE_FAULTS = setOf("flags", "more", "length", "direction", "interleave", "cap", "info-order")

    /** DATA payload per inner frame at MTU 64, 247 and 517: min(MTU-3, 512) - 25 secure - 12 header. */
    private val DATA_SIZES = listOf(24, 207, 475)

    private val TYPE_NAMES = mapOf(
        0x01 to "INFO", 0x02 to "TEXT", 0x03 to "BLOB", 0x04 to "CARD", 0x05 to "MIRROR", 0x06 to "ABORT",
        0x07 to "TICKET", 0x81 to "COMMAND", 0x82 to "BINARY", 0x83 to "RESUME",
    )

    private const val INFO_JSON = "{\"v\":1,\"fw\":\"0.0.0-test\",\"model\":\"HardwareOne\",\"line\":511,\"bin\":489,\"auth\":true,\"resume\":false}"

    // ---- File ------------------------------------------------------------------------------------

    /** The resource is the firmware's X4 byte for byte, so every vector below is the delivered one. */
    fun fileIsTheFirmwareCopy() = assertEquals(ConsoleFixtureX4.FIRMWARE_SHA256, x4.sha256())

    fun fileListsTheRecordVectors() {
        val v = x4.recordVectors
        assertEquals(73, v.size)
        assertEquals(v.size, v.map { it.id }.toSet().size)
        val counts = v.groupingBy { it.direction to it.source }.eachCount()
        assertEquals(
            mapOf(("p4_to_phone" to "p4_production") to 17, ("p4_to_phone" to "contract") to 34, ("phone_to_p4" to "p4_production") to 22),
            counts,
        )
        for (vector in v) {
            assertTrue(vector.say("verdict"), vector.verdict == "ok" || vector.verdict == "malformed")
            assertEquals(vector.say("fault offset"), vector.malformed, vector.faultOffset >= 0)
            assertEquals(vector.say("fault"), vector.malformed, vector.fault != "none")
        }
    }

    fun fileTablesMatchTheCodec() {
        val types = x4.json.getJSONObject("types")
        val expectedTypes = mapOf(
            "INFO" to ConsoleRecords.INFO, "TEXT" to ConsoleRecords.TEXT, "BLOB" to ConsoleRecords.BLOB,
            "CARD" to ConsoleRecords.CARD, "MIRROR" to ConsoleRecords.MIRROR, "ABORT" to ConsoleRecords.ABORT,
            "TICKET" to ConsoleRecords.TICKET, "COMMAND" to ConsoleRecords.COMMAND, "BINARY" to ConsoleRecords.BINARY,
            "RESUME" to ConsoleRecords.RESUME,
        )
        assertEquals(expectedTypes.keys, types.keySet())
        for ((name, code) in expectedTypes) assertEquals(name, code, types.getInt(name))

        val limits = x4.json.getJSONObject("limits")
        val expectedLimits = mapOf(
            "payload" to ConsoleRecords.PAYLOAD_MAX, "chain" to ConsoleRecords.CHAIN_CAP, "info" to ConsoleRecords.INFO_MAX,
            "text" to ConsoleRecords.TEXT_MAX, "card" to ConsoleRecords.CARD_MAX, "mirror" to ConsoleRecords.MIRROR_MAX,
            "command" to ConsoleRecords.COMMAND_MAX, "binary_min" to ConsoleRecords.BINARY_MIN,
            "binary_max" to ConsoleRecords.BINARY_MAX, "unknown" to ConsoleRecords.UNKNOWN_MAX,
            // The P4 cuts each INFO string at 64 escaped bytes; the phone only reads INFO.
            "info_field" to 64,
        )
        assertEquals(expectedLimits.keys, limits.keySet())
        for ((name, value) in expectedLimits) assertEquals(name, value, limits.getInt(name))
        assertEquals(4608, ConsoleRecords.CHAIN_CAP)
        assertEquals(4, ConsoleRecords.HEADER)
        assertEquals(0x01, ConsoleRecords.MORE)

        assertEquals("004857314f544101", x4.json.getString("binary_prefix_hex"))
        assertEquals(x4.json.getString("binary_prefix_hex"), hexOf(ConsoleRecords.OTA_MAGIC))
        // A fresh copy each read: a caller cannot change the codec's prefix.
        ConsoleRecords.OTA_MAGIC.fill(0)
        assertEquals("004857314f544101", hexOf(ConsoleRecords.OTA_MAGIC))
    }

    fun fileStatesTheRules() {
        assertEquals("type u8 | flags u8 (bit0 MORE, bits 1-7 zero) | len u16 LE | payload", x4.json.getString("record_header"))
        assertEquals(
            listOf(
                "INFO is the first record of every console stream, and comes once",
                "MORE is legal on TEXT and BLOB only; MORE on any other type, unknown and reserved types included, is malformed",
                "a chain is TEXT or BLOB records with MORE ended by one without MORE (at most 4608 bytes); a record with MORE that brings the chain to 4608 is malformed (no continuation could fit)",
                "inside an open chain only the same type or ABORT may follow; unknown types and the reserved type addressed to the receiver are skipped there as anywhere",
                "ABORT ends an open chain (output not confirmed); with no chain open it is ignored",
                "unknown types (0..1024 bytes, no MORE) and the reserved type addressed to the receiver (TICKET at the phone, RESUME at the P4) are skipped and counted; a known type sent the wrong way is malformed",
                "BINARY must start with 00 48 57 31 4f 54 41 01 (00 HW1OTA 01)",
                "the phone answers a malformed record with stream RESET 1; the P4 closes the stream with CLOSE 1 after its tx drains",
            ),
            x4.strings("rules"),
        )
    }

    /** Each fault the phone can report has a vector, and no vector names one it cannot. */
    fun fileExercisesEveryPhoneFault() {
        val atPhone = x4.recordVectors.filter { it.direction == "p4_to_phone" && it.malformed }
        assertEquals(PHONE_FAULTS, atPhone.map { it.fault }.toSet())
        for (v in atPhone) assertEquals(v.say("action"), "stream_reset_1", v.receiverAction)
    }

    /** INFO is compact JSON in the documented key order, announcing the COMMAND and BINARY bounds. */
    fun infoRecordsCarryTheDocumentedJson() {
        val infos = x4.recordVectors.filter { it.direction == "p4_to_phone" }
            .flatMap { v -> v.deliveries.filter { it.kind == "info" } }
        assertTrue(infos.isNotEmpty())
        val keys = Regex("\"(v|fw|model|line|bin|auth|resume)\":")
        for (d in infos) {
            val text = String(unhex(d.hex), Charsets.UTF_8)
            assertEquals(listOf("v", "fw", "model", "line", "bin", "auth", "resume"), keys.findAll(text).map { it.groupValues[1] }.toList())
            val info = JSONObject(text)
            assertEquals(1, info.getInt("v"))
            assertEquals(ConsoleRecords.COMMAND_MAX, info.getInt("line"))
            assertEquals(ConsoleRecords.BINARY_MAX, info.getInt("bin"))
            assertTrue(info.getBoolean("auth"))
            assertFalse(info.getBoolean("resume"))
            assertTrue(text.length <= ConsoleRecords.INFO_MAX)
        }
    }

    // ---- Vectors ---------------------------------------------------------------------------------

    fun checkVector(v: ConsoleX4Vector) {
        checkListing(v)
        when (v.direction) {
            "p4_to_phone" -> checkAtPhone(v)
            "phone_to_p4" -> checkFromPhone(v)
            else -> fail(v.say("unknown direction ${v.direction}"))
        }
    }

    /** The fixture's record listing is where the stream has it: header fields, payload and offsets. */
    private fun checkListing(v: ConsoleX4Vector) {
        val stream = v.stream
        var expectedOffset = 0
        for ((k, r) in v.records.withIndex()) {
            val say = v.say("record $k")
            assertEquals(say, expectedOffset, r.offset)
            assertEquals(say, r.code, stream[r.offset].toInt() and 0xff)
            assertEquals(say, r.flags, stream[r.offset + 1].toInt() and 0xff)
            assertEquals(say, r.len, (stream[r.offset + 2].toInt() and 0xff) or ((stream[r.offset + 3].toInt() and 0xff) shl 8))
            assertEquals(say, TYPE_NAMES[r.code] ?: "UNKNOWN", r.type)
            val payloadEnd = minOf(stream.size, r.offset + ConsoleRecords.HEADER + r.len)
            assertEquals(say, hexOf(stream.copyOfRange(r.offset + ConsoleRecords.HEADER, payloadEnd)), r.payloadHex)
            val last = k == v.records.lastIndex
            if (v.malformed && last) {
                assertEquals(say, "malformed", r.verdict)
                assertEquals(say, v.fault, r.fault)
                assertEquals(say, v.faultOffset, r.offset)
            } else {
                assertTrue(say, r.verdict in setOf("deliver", "skip", "ignore"))
                assertEquals(say, "none", r.fault)
            }
            expectedOffset = r.offset + ConsoleRecords.HEADER + r.len
        }
        if (!v.malformed) assertEquals(v.say("records cover the stream"), stream.size, expectedOffset)
        assertEquals(v.say("skip count"), v.skipped, v.records.count { it.verdict == "skip" })
        assertEquals(v.say("ignore count"), v.ignored, v.records.count { it.verdict == "ignore" })
    }

    /** What one receiver made of a stream fed in [chunks]. */
    private class Outcome(val events: List<ConsoleEvent>, val fault: String?, val skipped: Int, val ignored: Int)

    private fun run(receiver: ConsoleReceiver, stream: ByteArray, chunks: List<Int>): Outcome {
        val events = ArrayList<ConsoleEvent>()
        var fault: String? = null
        var off = 0
        for (n in chunks) {
            try {
                events += receiver.feed(stream, off, n)
            } catch (e: ConsoleMalformed) {
                events += e.delivered
                fault = e.reason
                break
            }
            off += n
        }
        return Outcome(events, fault, receiver.skipped, receiver.ignored)
    }

    private fun splits(v: ConsoleX4Vector, size: Int): Map<String, List<Int>> {
        val out = linkedMapOf("whole" to listOf(size), "bytes" to List(size) { 1 })
        for (d in DATA_SIZES) out["data $d"] = fixedChunks(size, d)
        val random = Random(v.id.hashCode())
        repeat(3) { round ->
            val chunks = ArrayList<Int>()
            var left = size
            while (left > 0) {
                val n = minOf(left, 1 + random.nextInt(600))
                chunks += n
                left -= n
            }
            out["random $round"] = chunks
        }
        return out
    }

    private fun fixedChunks(size: Int, chunk: Int): List<Int> =
        List((size + chunk - 1) / chunk) { minOf(chunk, size - it * chunk) }

    private fun checkAtPhone(v: ConsoleX4Vector) {
        assertEquals(v.say("action"), if (v.malformed) "stream_reset_1" else "none", v.receiverAction)
        val stream = v.stream
        for ((name, chunks) in splits(v, stream.size)) {
            val say = "split $name"
            val outcome = run(ConsoleReceiver(), stream, chunks)
            assertEvents(v, say, outcome.events)
            assertEquals(v.say("$say: fault"), if (v.malformed) v.fault else null, outcome.fault)
            assertEquals(v.say("$say: skipped"), v.skipped, outcome.skipped)
            assertEquals(v.say("$say: ignored"), v.ignored, outcome.ignored)
        }

        // Byte by byte, a fault fires on the byte that completes the bad record's header.
        val receiver = ConsoleReceiver()
        var thrownAt = -1
        for (i in stream.indices) {
            try {
                receiver.feed(stream, i, 1)
            } catch (e: ConsoleMalformed) {
                thrownAt = i
                break
            }
        }
        if (v.malformed) {
            assertEquals(v.say("fault byte"), v.faultOffset + ConsoleRecords.HEADER - 1, thrownAt)
            assertEquals(v.say("latched fault"), v.fault, receiver.fault)
            val again = assertThrows(ConsoleMalformed::class.java) { receiver.feed(stream) }
            assertEquals(v.say("latched reason"), v.fault, again.reason)
            assertTrue(v.say("nothing handed on while latched"), again.delivered.isEmpty())
            assertThrows(ConsoleMalformed::class.java) { receiver.feed(ByteArray(0)) }
        } else {
            assertEquals(v.say("no fault"), -1, thrownAt)
            assertNull(v.say("no fault"), receiver.fault)
        }

        // A reset receiver is a fresh one.
        receiver.reset()
        assertNull(receiver.fault)
        assertEquals(0, receiver.skipped)
        assertEquals(0, receiver.ignored)
        val replay = run(receiver, stream, listOf(stream.size))
        assertEvents(v, "after reset", replay.events)
        assertEquals(v.say("after reset: fault"), if (v.malformed) v.fault else null, replay.fault)
    }

    private fun assertEvents(v: ConsoleX4Vector, how: String, events: List<ConsoleEvent>) {
        assertEquals(v.say("$how: events ${events.map { it.javaClass.simpleName }}"), v.deliveries.size, events.size)
        for ((k, pair) in v.deliveries.zip(events).withIndex()) {
            val (d, e) = pair
            val say = v.say("$how: delivery $k (${d.kind})")
            val bytes = unhex(d.hex)
            // Text kinds: the receiver decodes the whole record or chain as UTF-8.
            val text = String(bytes, Charsets.UTF_8)
            d.utf8?.let { assertEquals(say, it, text) }
            when (d.kind) {
                "info" -> assertEquals(say, text, (e as? ConsoleEvent.Info ?: wrongEvent(say, e)).json)
                "text" -> assertEquals(say, text, (e as? ConsoleEvent.Text ?: wrongEvent(say, e)).message)
                "card" -> assertEquals(say, text, (e as? ConsoleEvent.Card ?: wrongEvent(say, e)).json)
                "mirror" -> assertEquals(say, text, (e as? ConsoleEvent.Mirror ?: wrongEvent(say, e)).text)
                "blob" -> assertArrayEquals(say, bytes, (e as? ConsoleEvent.Blob ?: wrongEvent(say, e)).bytes)
                // The fixture lists the cut chain's bytes; the phone drops them ("output not confirmed").
                "abort" -> assertSame(say, ConsoleEvent.Abort, e)
                else -> fail("$say: unknown kind")
            }
        }
    }

    private fun wrongEvent(say: String, e: ConsoleEvent): Nothing = throw AssertionError("$say: got ${e.javaClass.simpleName}")

    /** The P4's verdicts on phone bytes, against the phone's own encoders. */
    private fun checkFromPhone(v: ConsoleX4Vector) {
        assertEquals(v.say("action"), if (v.malformed) "close_1" else "none", v.receiverAction)
        val stream = v.stream
        val delivered = v.records.filter { it.verdict == "deliver" }
        assertEquals(v.say("deliveries"), delivered.size, v.deliveries.size)
        for ((r, d) in delivered.zip(v.deliveries)) {
            assertEquals(v.say("delivery kind"), if (r.code == ConsoleRecords.COMMAND) "command" else "binary", d.kind)
            assertEquals(v.say("delivery bytes"), r.payloadHex, d.hex)
        }
        for ((k, r) in v.records.withIndex()) {
            val say = v.say("record $k (${r.type})")
            val end = minOf(stream.size, r.offset + ConsoleRecords.HEADER + r.len)
            val record = stream.copyOfRange(r.offset, end)
            val payload = unhex(r.payloadHex)
            when (r.verdict) {
                "deliver" -> when (r.code) {
                    ConsoleRecords.COMMAND -> {
                        assertTrue(say, ConsoleRecords.isValidCommand(payload))
                        assertEquals(say, hexOf(record), hexOf(ConsoleRecords.encodeCommand(payload)))
                    }
                    ConsoleRecords.BINARY -> {
                        assertTrue(say, ConsoleRecords.isValidBinary(payload))
                        assertEquals(say, hexOf(record), hexOf(ConsoleRecords.encodeBinary(payload)))
                    }
                    else -> fail("$say: the P4 delivers only COMMAND and BINARY")
                }
                // RESUME (reserved) and unknown types: the phone has no writer for them.
                "skip" -> assertTrue(say, r.code != ConsoleRecords.COMMAND && r.code != ConsoleRecords.BINARY)
                "malformed" -> assertPhoneCannotWrite(say, r, record, payload)
                else -> fail("$say: verdict ${r.verdict} at the P4")
            }
        }
    }

    /** A record the P4 refuses never comes out of the phone's encoders. */
    private fun assertPhoneCannotWrite(say: String, r: ConsoleX4Record, record: ByteArray, payload: ByteArray) {
        when (r.code) {
            ConsoleRecords.COMMAND -> if (ConsoleRecords.isValidCommand(payload)) {
                // Only the flags can be wrong, and the encoder writes none.
                assertTrue(say, r.fault == "flags" || r.fault == "more")
                val encoded = ConsoleRecords.encodeCommand(payload)
                assertEquals(say, 0, encoded[1].toInt())
                assertNotEquals(say, hexOf(record), hexOf(encoded))
            } else {
                assertEquals(say, "length", r.fault)
                assertThrows(say, IllegalArgumentException::class.java) { ConsoleRecords.encodeCommand(payload) }
            }
            ConsoleRecords.BINARY -> if (ConsoleRecords.isValidBinary(payload)) {
                assertTrue(say, r.fault == "flags" || r.fault == "more")
                val encoded = ConsoleRecords.encodeBinary(payload)
                assertEquals(say, 0, encoded[1].toInt())
                assertNotEquals(say, hexOf(record), hexOf(encoded))
            } else {
                assertTrue(say, r.fault == "length" || r.fault == "magic")
                assertThrows(say, IllegalArgumentException::class.java) { ConsoleRecords.encodeBinary(payload) }
            }
            // A P4 → phone type, an unknown type: the phone writes only COMMAND and BINARY.
            else -> assertTrue(say, r.fault in setOf("direction", "more", "length"))
        }
    }

    // ---- Contract rules no vector separates ------------------------------------------------------

    private fun rec(type: Int, flags: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(ConsoleRecords.HEADER + payload.size)
        out[0] = type.toByte()
        out[1] = flags.toByte()
        out[2] = payload.size.toByte()
        out[3] = (payload.size ushr 8).toByte()
        payload.copyInto(out, ConsoleRecords.HEADER)
        return out
    }

    private fun rec(type: Int, flags: Int, text: String) = rec(type, flags, text.toByteArray(Charsets.UTF_8))

    private fun info() = rec(ConsoleRecords.INFO, 0, INFO_JSON)

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) {
            p.copyInto(out, o)
            o += p.size
        }
        return out
    }

    private fun faultOf(stream: ByteArray): String =
        assertThrows(ConsoleMalformed::class.java) { ConsoleReceiver().feed(stream) }.reason

    fun skippedTypesBeforeInfo() {
        val stream = concat(
            rec(0x40, 0, "abc"),
            rec(ConsoleRecords.TICKET, 0, ByteArray(18)),
            rec(0x7f, 0, ByteArray(0)),
            info(),
            rec(ConsoleRecords.TEXT, 0, "OK"),
        )
        val receiver = ConsoleReceiver()
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text("OK")), receiver.feed(stream))
        assertEquals(3, receiver.skipped)
        // Still bounded before INFO: MORE or 1025 bytes on an unknown type is malformed.
        assertEquals("more", faultOf(rec(0x40, ConsoleRecords.MORE, "abc")))
        assertEquals("length", faultOf(rec(0x40, 0, ByteArray(1025))))
        assertEquals("more", faultOf(rec(ConsoleRecords.TICKET, ConsoleRecords.MORE, ByteArray(18))))
    }

    fun abortBeforeInfoIsInfoOrder() {
        assertEquals("info-order", faultOf(rec(ConsoleRecords.ABORT, 0, ByteArray(0))))
        // After INFO with no chain open, the same record is ignored and counted.
        val receiver = ConsoleReceiver()
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON)), receiver.feed(concat(info(), rec(ConsoleRecords.ABORT, 0, ByteArray(0)))))
        assertEquals(1, receiver.ignored)
    }

    fun badFirstRecordReportsItsHeaderFault() {
        assertEquals("direction", faultOf(rec(ConsoleRecords.COMMAND, 0, "help")))
        assertEquals("direction", faultOf(rec(ConsoleRecords.RESUME, 0, ByteArray(16))))
        assertEquals("flags", faultOf(rec(ConsoleRecords.TEXT, 0x02, "OK")))
        assertEquals("flags", faultOf(rec(ConsoleRecords.INFO, 0x80, INFO_JSON)))
        assertEquals("more", faultOf(rec(ConsoleRecords.CARD, ConsoleRecords.MORE, "{}")))
        assertEquals("length", faultOf(rec(ConsoleRecords.TEXT, 0, ByteArray(0))))
        assertEquals("length", faultOf(rec(ConsoleRecords.ABORT, 0, ByteArray(1))))
        // A sound header that is simply not INFO is the order fault.
        assertEquals("info-order", faultOf(rec(ConsoleRecords.TEXT, 0, "OK")))
        assertEquals("info-order", faultOf(rec(ConsoleRecords.BLOB, ConsoleRecords.MORE, ByteArray(10))))
    }

    /**
     * hw1rec headerFault: flag bits 1–7, then a phone → P4 type, then MORE where it is not allowed,
     * then the length bounds; each shows on the header alone, first record or not.
     */
    fun headerFaultsInTheFirmwaresOrder() {
        fun header(type: Int, flags: Int, len: Int) = byteArrayOf(type.toByte(), flags.toByte(), len.toByte(), (len ushr 8).toByte())
        val cases = listOf(
            header(ConsoleRecords.COMMAND, 0x03, 0) to "flags", // flags, direction, length
            header(ConsoleRecords.TEXT, 0x02, 0) to "flags", // flags, length
            header(ConsoleRecords.COMMAND, ConsoleRecords.MORE, 4) to "direction", // direction, more
            header(ConsoleRecords.BINARY, 0, 2000) to "direction", // direction, length
            header(ConsoleRecords.CARD, ConsoleRecords.MORE, 513) to "more", // more, length
            header(ConsoleRecords.ABORT, ConsoleRecords.MORE, 1) to "more", // more, length
            header(0x40, ConsoleRecords.MORE, 1025) to "more", // more, length (unknown type)
            header(ConsoleRecords.TICKET, ConsoleRecords.MORE, 1025) to "more", // more, length (reserved)
            header(ConsoleRecords.INFO, 0, 257) to "length",
            header(ConsoleRecords.MIRROR, 0, 0) to "length",
        )
        for ((bytes, fault) in cases) {
            val say = ConsoleFixtureX4.hexOf(bytes)
            assertEquals("first $say", fault, faultOf(bytes))
            val receiver = ConsoleReceiver()
            receiver.feed(info())
            assertEquals("after INFO $say", fault, assertThrows(ConsoleMalformed::class.java) { receiver.feed(bytes) }.reason)
            val inChain = ConsoleReceiver()
            inChain.feed(concat(info(), rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, "open")))
            assertEquals("in a chain $say", fault, assertThrows(ConsoleMalformed::class.java) { inChain.feed(bytes) }.reason)
        }
    }

    /** A character's bytes may straddle the records of a chain: the chain decodes as one text. */
    fun utf8IsDecodedPerChain() {
        val message = "é€😀 ok"
        val bytes = message.toByteArray(Charsets.UTF_8)
        for (cut in 1 until bytes.size) {
            val stream = concat(
                info(),
                rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, bytes.copyOfRange(0, cut)),
                rec(ConsoleRecords.TEXT, 0, bytes.copyOfRange(cut, bytes.size)),
            )
            for (chunk in listOf(stream.size, 1, 5)) {
                val events = run(ConsoleReceiver(), stream, fixedChunks(stream.size, chunk)).events
                assertEquals("cut $cut chunk $chunk", listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text(message)), events)
            }
        }
        // A record on its own is no message: nothing is handed on until the chain ends.
        val receiver = ConsoleReceiver()
        receiver.feed(info())
        assertTrue(receiver.feed(rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, bytes.copyOfRange(0, 1))).isEmpty())
        assertEquals(listOf(ConsoleEvent.Text(message)), receiver.feed(rec(ConsoleRecords.TEXT, 0, bytes.copyOfRange(1, bytes.size))))
    }

    fun chainsUpToTheCapInAnySizes() {
        val body = ByteArray(ConsoleRecords.CHAIN_CAP) { (it * 7 + 3).toByte() }
        for (sizes in listOf(List(9) { 512 }, listOf(4607 - 4 * 1024, 1024, 1024, 1024, 1024, 1), List(4608 / 256) { 256 })) {
            assertEquals(ConsoleRecords.CHAIN_CAP, sizes.sum())
            var o = 0
            val records = sizes.mapIndexed { k, n ->
                rec(ConsoleRecords.BLOB, if (k < sizes.lastIndex) ConsoleRecords.MORE else 0, body.copyOfRange(o, o + n)).also { o += n }
            }
            val events = ConsoleReceiver().feed(concat(info(), *records.toTypedArray()))
            assertEquals("sizes $sizes", listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Blob(body)), events)
        }
        // 4607 with MORE leaves room for one more byte; the next record may not overshoot.
        val head = (0 until 4).map { rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, ByteArray(1024) { 'a'.code.toByte() }) }
        val at4607 = concat(info(), *head.toTypedArray(), rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, ByteArray(511) { 'b'.code.toByte() }))
        val receiver = ConsoleReceiver()
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON)), receiver.feed(at4607))
        val over = assertThrows(ConsoleMalformed::class.java) { receiver.feed(rec(ConsoleRecords.TEXT, 0, "cd")) }
        assertEquals("cap", over.reason)
    }

    fun faultShowsWhenItsHeaderCompletes() {
        val receiver = ConsoleReceiver()
        receiver.feed(info())
        // A TEXT header announcing 1025 bytes: refused on its fourth byte, before any payload.
        val header = rec(ConsoleRecords.TEXT, 0, ByteArray(0)).also { it[2] = 0x01; it[3] = 0x04 }
        assertTrue(receiver.feed(header, 0, 3).isEmpty())
        assertEquals("length", assertThrows(ConsoleMalformed::class.java) { receiver.feed(header, 3, 1) }.reason)
    }

    fun faultLatchesUntilReset() {
        val receiver = ConsoleReceiver()
        assertEquals("info-order", assertThrows(ConsoleMalformed::class.java) { receiver.feed(rec(ConsoleRecords.TEXT, 0, "OK")) }.reason)
        assertEquals("info-order", receiver.fault)
        for (next in listOf(info(), ByteArray(0), rec(ConsoleRecords.TEXT, 0, "OK"))) {
            val again = assertThrows(ConsoleMalformed::class.java) { receiver.feed(next) }
            assertEquals("info-order", again.reason)
            assertTrue(again.delivered.isEmpty())
        }
        receiver.reset()
        assertNull(receiver.fault)
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text("OK")), receiver.feed(concat(info(), rec(ConsoleRecords.TEXT, 0, "OK"))))
    }

    fun eventsBeforeAFaultComeWithIt() {
        val stream = concat(
            info(),
            rec(ConsoleRecords.TEXT, 0, "one"),
            rec(ConsoleRecords.CARD, 0, "{\"kind\":\"system\"}"),
            rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, "two"),
            rec(ConsoleRecords.MIRROR, 0, "interleaved"),
            rec(ConsoleRecords.TEXT, 0, "never"),
        )
        val e = assertThrows(ConsoleMalformed::class.java) { ConsoleReceiver().feed(stream) }
        assertEquals("interleave", e.reason)
        assertEquals("interleave", e.message)
        assertEquals(
            listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text("one"), ConsoleEvent.Card("{\"kind\":\"system\"}")),
            e.delivered,
        )
    }

    fun resetDropsAnOpenChain() {
        // An open chain and a partial header pending, as a stream that ended mid-message leaves them.
        val pending = concat(info(), rec(ConsoleRecords.TEXT, ConsoleRecords.MORE, "stale "), rec(ConsoleRecords.TEXT, 0, "x").copyOf(3))
        // A new stream starts with INFO again...
        val first = ConsoleReceiver()
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON)), first.feed(pending))
        first.reset()
        assertEquals("info-order", assertThrows(ConsoleMalformed::class.java) { first.feed(rec(ConsoleRecords.TEXT, 0, "fresh")) }.reason)
        // ...and none of the old chain reaches its next message.
        val second = ConsoleReceiver()
        second.feed(pending)
        second.reset()
        assertEquals(
            listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text("fresh")),
            second.feed(concat(info(), rec(ConsoleRecords.TEXT, 0, "fresh"))),
        )
    }

    fun feedHonoursItsRange() {
        val stream = concat(info(), rec(ConsoleRecords.TEXT, 0, "OK"))
        val padded = concat(byteArrayOf(0x7a, 0x7a, 0x7a), stream, byteArrayOf(0x7a, 0x7a))
        val receiver = ConsoleReceiver()
        assertTrue(receiver.feed(padded, 3, 0).isEmpty())
        assertEquals(listOf(ConsoleEvent.Info(INFO_JSON), ConsoleEvent.Text("OK")), receiver.feed(padded, 3, stream.size))
        // The default length runs to the end of the array from off.
        assertEquals(listOf(ConsoleEvent.Text("OK")), receiver.feed(concat(byteArrayOf(9, 9), rec(ConsoleRecords.TEXT, 0, "OK")), 2))
        for ((off, len) in listOf(-1 to 1, 0 to -1, 0 to padded.size + 1, padded.size to 1)) {
            assertThrows("$off+$len", IllegalArgumentException::class.java) { receiver.feed(padded, off, len) }
        }
    }

    fun encodeCommandBounds() {
        assertEquals("8100040068656c70", hexOf(ConsoleRecords.encodeCommand("help".toByteArray(Charsets.US_ASCII))))
        assertEquals("8100010078", hexOf(ConsoleRecords.encodeCommand(byteArrayOf(0x78))))
        val max = ByteArray(511) { 'x'.code.toByte() }
        assertEquals("8100ff01", hexOf(ConsoleRecords.encodeCommand(max).copyOf(4)))
        assertEquals(515, ConsoleRecords.encodeCommand(max).size)
        for (bad in listOf(ByteArray(0), ByteArray(512) { 'x'.code.toByte() }, "a\nb".toByteArray(), "help\n".toByteArray(), "\n".toByteArray())) {
            assertFalse(ConsoleRecords.isValidCommand(bad))
            assertThrows(IllegalArgumentException::class.java) { ConsoleRecords.encodeCommand(bad) }
        }
        // Only the line feed is the phone's rule: CR, TAB and NUL reach the P4, which maps them (erratum 4).
        assertEquals("810006006c73092f0d00", hexOf(ConsoleRecords.encodeCommand(byteArrayOf(0x6c, 0x73, 0x09, 0x2f, 0x0d, 0x00))))
        // The input is copied, not kept.
        val line = "status".toByteArray()
        val encoded = ConsoleRecords.encodeCommand(line)
        line.fill(0)
        assertEquals("81000600737461747573", hexOf(encoded))
    }

    fun encodeBinaryBounds() {
        val magic = ConsoleRecords.OTA_MAGIC
        fun frame(n: Int) = ByteArray(n) { if (it < magic.size) magic[it] else (it * 13).toByte() }
        // 13 bytes: the 8-byte prefix, the 4-byte offset and one chunk byte.
        val smallest = ConsoleFixtureX4.unhex("004857314f544101" + "00000000" + "9c")
        assertEquals("82000d00" + "004857314f544101" + "00000000" + "9c", hexOf(ConsoleRecords.encodeBinary(smallest)))
        assertEquals("8200e901", hexOf(ConsoleRecords.encodeBinary(frame(489)).copyOf(4)))
        for (n in listOf(0, 8, 12, 490, 1024)) {
            assertFalse("$n bytes", ConsoleRecords.isValidBinary(frame(n)))
            assertThrows(IllegalArgumentException::class.java) { ConsoleRecords.encodeBinary(frame(n)) }
        }
        for (i in magic.indices) {
            val bad = frame(64).also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertFalse("prefix byte $i", ConsoleRecords.isValidBinary(bad))
            assertThrows(IllegalArgumentException::class.java) { ConsoleRecords.encodeBinary(bad) }
        }
    }

    fun eventsShowNoContent() {
        val secret = "pw-Synthetic#42"
        val events = listOf(
            ConsoleEvent.Info("{\"fw\":\"$secret\"}"), ConsoleEvent.Text(secret), ConsoleEvent.Card(secret),
            ConsoleEvent.Mirror(secret), ConsoleEvent.Blob(secret.toByteArray()), ConsoleEvent.Abort,
        )
        for (e in events) assertFalse(e.toString(), e.toString().contains("Synthetic"))
        assertEquals(ConsoleEvent.Blob(byteArrayOf(1, 2)), ConsoleEvent.Blob(byteArrayOf(1, 2)))
        assertEquals(ConsoleEvent.Blob(byteArrayOf(1, 2)).hashCode(), ConsoleEvent.Blob(byteArrayOf(1, 2)).hashCode())
        assertNotEquals(ConsoleEvent.Blob(byteArrayOf(1, 2)), ConsoleEvent.Blob(byteArrayOf(1, 3)))
        assertFalse(ConsoleMalformed("cap").toString().contains("Synthetic"))
    }
}
