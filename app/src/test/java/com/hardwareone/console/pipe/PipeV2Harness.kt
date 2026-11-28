package com.hardwareone.console.pipe

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/*
 * Shared plumbing for the phone link v2 fixture tests (X1 sessions, X2 negative vectors). It is the
 * Kotlin counterpart of the firmware reference phone's test harness
 * (`tools/phone_link_peer/hw1peer/tests/pipe_harness.py`): a [V2Link] is one phone-side session the
 * way the engine drives it, the phone's own [PipeSecureChannel] (outer layer, the fixtures'
 * synthetic key and nonce), a [PipeSession], a 30 ms notification gate and a millisecond clock the
 * test advances. P4 values go in through [V2Link.p4]; [V2Link.step] runs the session's tick and,
 * when the gate allows, seals and "notifies" one frame, recording it in [V2Link.sent].
 *
 * The fakes behave like the X1 fixture's scripted phone (`phone_rules`): the console sink and the
 * relay take every P4 byte at once.
 */

/** A firmware fixture under `/pipe/`, with its bytes for the SHA-256 check. */
class Fixture(val name: String) {
    val raw: ByteArray by lazy {
        Fixture::class.java.getResourceAsStream("/pipe/$name")?.use { it.readBytes() }
            ?: throw AssertionError("missing test resource /pipe/$name")
    }
    val json: JSONObject by lazy { JSONObject(String(raw, Charsets.UTF_8)) }
    val sha256: String get() = toHex(MessageDigest.getInstance("SHA-256").digest(raw))

    fun hexOf(key: String): ByteArray = hex(json.getString(key))
}

val X1 = Fixture("phone_pipe_v2_sessions.json")
val X2 = Fixture("phone_pipe_v2_negative.json")
val X4 = Fixture("phone_console_v2_records.json")

/** One fixture frame (X1 and X2 share the layout). */
class FxFrame(o: JSONObject) {
    val i = o.getInt("i")
    val t = o.getLong("t_ms")
    val fromP4 = o.getString("dir") == "p4_to_phone"
    val kind: String = o.getString("kind")
    val value: ByteArray = hex(o.getString("value_hex"))
    val counter: Long? = if (o.has("counter")) o.getLong("counter") else null
    val op: String? = o.optString("op").ifEmpty { null }
    val stream: Int = o.optInt("stream", -1)
    val seq: Long = o.optLong("seq", -1)
    val flags: Int = o.optInt("flags", -1)
    val body: ByteArray = if (o.has("body_hex")) hex(o.getString("body_hex")) else ByteArray(0)
    val inner: ByteArray? = if (o.has("inner_hex")) hex(o.getString("inner_hex")) else null
    override fun toString(): String = "frame $i ($kind${op?.let { " $it" } ?: ""} s$stream @${t}ms)"
}

fun framesOf(a: JSONArray): List<FxFrame> = List(a.length()) { FxFrame(a.getJSONObject(it)) }

fun x1Session(mtu: Int): JSONObject {
    val a = X1.json.getJSONArray("sessions")
    return (0 until a.length()).map { a.getJSONObject(it) }.single { it.getInt("att_mtu") == mtu }
}

fun x1Frames(mtu: Int): List<FxFrame> = framesOf(x1Session(mtu).getJSONArray("frames"))

/** The X1 phone's pipe HELLO_ACK nonce (pipe_nonces.phone_hex). */
val X1_PHONE_PIPE_NONCE: ByteArray get() = hex(X1.json.getJSONObject("pipe_nonces").getString("phone_hex"))

/**
 * A random source for replay: the fixture's secure nonce for 16-byte draws, the pipe HELLO_ACK
 * nonce for 8-byte draws, then the queued [cookies] (or `70 69 6e NN` little-endian, the
 * generator's counter) for 4-byte draws (PING).
 */
class FixedRandom(private val cookies: ArrayDeque<ByteArray> = ArrayDeque()) : (ByteArray) -> Unit {
    private var counter = 0x70696E00L
    var pings = 0
        private set

    override fun invoke(out: ByteArray) {
        val v = when (out.size) {
            16 -> X1.hexOf("phone_nonce_hex")
            8 -> X1_PHONE_PIPE_NONCE
            4 -> {
                pings++
                cookies.removeFirstOrNull() ?: le32(++counter)
            }
            else -> throw AssertionError("unexpected draw of ${out.size} bytes")
        }
        v.copyInto(out)
    }
}

/** A console sink that keeps everything (and can call a record malformed). */
class RecordingConsole : PipeSession.ConsoleSink {
    class End(val id: Int, val how: PipeSession.EndHow, val code: Int) {
        override fun toString(): String = "($id, $how, $code)"
    }

    val opens = ArrayList<Int>()
    val bytes = LinkedHashMap<Int, ByteArrayOutputStream>()
    val ends = ArrayList<End>()
    var current = 0
    /** Answer false once this many bytes have arrived on the current stream. */
    var malformedAt: Int? = null

    override fun onConsoleOpen(id: Int) {
        opens += id
        bytes[id] = ByteArrayOutputStream()
        current = id
    }

    override fun onConsoleBytes(data: ByteArray, off: Int, len: Int): Boolean {
        val got = bytes.getValue(current)
        got.write(data, off, len)
        return malformedAt.let { it == null || got.size() < it }
    }

    override fun onConsoleEnd(id: Int, how: PipeSession.EndHow, code: Int) {
        ends += End(id, how, code)
        current = 0
    }

    fun endList(): List<Triple<Int, PipeSession.EndHow, Int>> = ends.map { Triple(it.id, it.how, it.code) }
}

/**
 * One phone-side link: channel + session + gate, on a test clock. [answer] decides each relay
 * OPEN at admission (null = admit and wait for [PipeSession.connected]); [acceptAtOnce] lists the
 * relay stream IDs whose TCP connect completes inside the OPEN's own receive (hw1peer's ACCEPT).
 */
class V2Link(
    val mtu: Int,
    start: Long,
    relayOn: Boolean = true,
    consoleWanted: Boolean = true,
    private val answer: (PipeTarget) -> PipeError? = { null },
    private val acceptAtOnce: Set<Int> = emptySet(),
    val random: FixedRandom = FixedRandom(),
) {
    class Sent(val t: Long, val value: ByteArray, val inner: ByteArray) {
        val frame: WireFrame get() = WireFrame(inner)
    }

    val console = RecordingConsole()
    /** Relay OPENs the session admitted (asked [answer] about), in order. */
    val admitted = ArrayList<PipeTarget>()
    /** Every stream end the session recorded (relay and console). */
    val ends = ArrayList<PipeSession.StreamEnd>()
    val refused = LinkedHashMap<PipeError, Int>()
    /** Every relay byte the session handed on, per stream; FINs drained to the socket. */
    val relayed = LinkedHashMap<Int, ByteArrayOutputStream>()
    val shut = ArrayList<Int>()
    val sent = ArrayList<Sent>()
    val channel: PipeSecureChannel
    val session: PipeSession
    var gateLast: Long
    private val out = ByteArray(PipeWire.VALUE_CAP)

    init {
        val frames = x1Frames(mtu)
        channel = PipeSecureChannel(X1.hexOf("psk_hex"), random, X1.hexOf("phone_private_key_hex"))
        assertArrayEquals("secure HELLO", frames[1].value, channel.hello())
        val reply = channel.receive(frames[2].value)
        assertTrue("CONFIRM", reply is PipeSecureChannel.Rx.Reply && reply.value.contentEquals(frames[3].value))
        assertEquals(PipeSecureChannel.Rx.Established, channel.receive(frames[4].value))
        session = PipeSession(
            PipeWire.frameLimit(mtu), start,
            admit = { t -> admitted += t; answer(t) },
            random = random,
            outcome = { what, error, _ -> if (what == PipeSession.Outcome.OPEN_ERR && error != null) refused[error] = (refused[error] ?: 0) + 1 },
            streamEnd = { ends += it },
            console = console, relayOn = relayOn, consoleWanted = consoleWanted,
        )
        // The gate remembers the CONFIRM notification.
        gateLast = frames[3].t
    }

    val over: Boolean get() = session.state == PipeSession.State.FAILED

    /** One P4 value: open it with the channel and hand the inner frame to the session. */
    fun p4(value: ByteArray, now: Long): Boolean {
        val rx = channel.receive(value)
        assertTrue("P4 value did not open: $rx", rx is PipeSecureChannel.Rx.Data)
        return p4Inner((rx as PipeSecureChannel.Rx.Data).plaintext, now)
    }

    /** A plaintext inner frame straight to the session (no outer layer). */
    fun p4Inner(frame: ByteArray, now: Long): Boolean {
        val before = session.streams.filter { it.state == PipeSession.StreamState.CONNECTING }.map { it.id }.toSet()
        val rx = session.receive(frame, frame.size, now)
        for (s in session.streams) {
            if (s.state == PipeSession.StreamState.CONNECTING && s.id in acceptAtOnce && s.id !in before) session.connected(s.id, now)
        }
        relayReads()
        return rx == PipeSession.Rx.ACCEPTED && !over
    }

    /** The relay reads every P4 byte at once, and shuts its output down once a FIN has drained. */
    fun relayReads() {
        for (s in session.streams) {
            if (s.console || s.state != PipeSession.StreamState.OPEN) continue
            val id = s.id
            val n = session.downPeek(id, out)
            if (n > 0) {
                relayed.getOrPut(id) { ByteArrayOutputStream() }.write(out, 0, n)
                session.downConsumed(id, n)
            }
            if (session.shutdownDue(id)) {
                shut += id
                session.outputShutdown(id)
            }
        }
    }

    /** At most one notification, when the gate allows (sealed, recorded, accepted). */
    fun pump(now: Long): Sent? {
        if (now - gateLast < 30) return null
        val n = session.peek(out, now)
        if (n == 0) return null
        val inner = out.copyOf(n)
        val value = channel.seal(inner) ?: throw AssertionError("seal refused")
        gateLast = now
        assertTrue("accept", session.accept(now))
        return Sent(now, value, inner).also { sent += it }
    }

    fun step(now: Long): Sent? {
        session.tick(now)
        return pump(now)
    }

    /** Step every millisecond in [from, until). */
    fun run(from: Long, until: Long): List<Sent> {
        val before = sent.size
        for (t in from until until) step(t)
        return sent.drop(before)
    }

    fun relayEnds(): List<Pair<Int, String>> = ends.filter { !it.console }.map { it.id to it.how }
}

/** Console records as (type, flags, payload, offset) from a byte stream of whole records. */
fun parseRecords(data: ByteArray): List<Triple<Int, Int, ByteArray>> = parseRecordsAt(data).map { Triple(it.first, it.second, it.third) }

fun parseRecordsAt(data: ByteArray): List<Quad> {
    val out = ArrayList<Quad>()
    var at = 0
    while (at + 4 <= data.size) {
        val len = u16(data, at + 2)
        if (at + 4 + len > data.size) break
        out += Quad(data[at].toInt() and 0xff, data[at + 1].toInt() and 0xff, data.copyOfRange(at + 4, at + 4 + len), at)
        at += 4 + len
    }
    assertEquals("trailing partial record", data.size, at)
    return out
}

class Quad(val first: Int, val second: Int, val third: ByteArray, val offset: Int)
