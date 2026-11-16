package com.hardwareone.console.pipe

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/*
 * Shared harness for the inner-protocol v2 fixture tests (X1 v2, X2 v2 and the v2 handshake
 * golden; owned by PipeFixtureX1V2SessionsTest, the others use it read-only).
 *
 *  - [V2Fixtures]: the firmware's v2 fixture files, copied verbatim from hardwareone-idf
 *    `tools/ble_secure/fixtures/` into `src/test/resources/pipe/`, with their SHA-256 pins
 *    (firmware-009 §3), checked before anything reads them.
 *  - [FxFrame]: one fixture frame, decoded field by field.
 *  - [V2Phone]: Android's phone side for one admitted session, built from the production classes
 *    ([PipeSecureChannel], [PipeSession], [ConsoleEndpoint], [DispatchingConnector]) exactly the way
 *    [PipeEngine] wires them, on a virtual elapsedRealtime clock with no threads or Bluetooth.
 */

/** The v2 fixtures and their pins. Every reader goes through [load], which checks the pin first. */
object V2Fixtures {
    const val X1_PATH = "/pipe/phone_pipe_v2_sessions.json"
    const val X1_SHA256 = "a29d385260b7619736044813620ea15c438b5f7605c5495667712e1eaa6aac73"
    const val X2_PATH = "/pipe/phone_pipe_v2_negative.json"
    const val X2_SHA256 = "04d4b25e46734bfc83cf004f6c03079a8175072a3c6bc2db46ab004ddb965660"
    const val GOLDEN_PATH = "/pipe/phone_secure_channel_v1_pipe_v2_vectors.json"
    const val GOLDEN_SHA256 = "82ebdb2ee13cea29febfbed7c10453b178393d097c638b207180c5b2ff7be44b"
    /** The frozen v1 golden (unchanged by v2; its 14 handshake/key fields equal the v2 golden's). */
    const val GOLDEN_V1_PATH = "/pipe/phone_secure_channel_v1_vectors.json"
    const val GOLDEN_V1_SHA256 = "0a53fe8c0a63a2d9f283aa52310e1ec787cfe42d15c9b8a61573d47172513b38"

    fun raw(path: String): ByteArray =
        (V2Fixtures::class.java.getResourceAsStream(path) ?: throw AssertionError("missing test resource $path")).use { it.readBytes() }

    fun sha256(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** The fixture at [path], after checking it is byte for byte the pinned firmware file. */
    fun load(path: String, sha256: String): JSONObject {
        val bytes = raw(path)
        assertEquals("$path is the firmware's file (firmware-009 §3 pin)", sha256, sha256(bytes))
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    val x1: JSONObject by lazy { load(X1_PATH, X1_SHA256) }
    val x2: JSONObject by lazy { load(X2_PATH, X2_SHA256) }
    val golden: JSONObject by lazy { load(GOLDEN_PATH, GOLDEN_SHA256) }
    val goldenV1: JSONObject by lazy { load(GOLDEN_V1_PATH, GOLDEN_V1_SHA256) }

    /** The PSK of X1's synthetic passphrase, derived by Android's own rule. */
    val psk: ByteArray by lazy {
        val ok = PipeSecret.normalize(x1.getString("passphrase_utf8")) as PipeSecret.Result.Ok
        PipeSecret.derivePsk(ok.bytes)
    }

    fun x1Session(mtu: Int): JSONObject =
        x1.getJSONArray("sessions").let { a -> List(a.length()) { a.getJSONObject(it) } }.single { it.getInt("att_mtu") == mtu }

    fun frames(o: JSONObject): List<FxFrame> = o.getJSONArray("frames").let { a -> List(a.length()) { FxFrame(a.getJSONObject(it)) } }

    /** X1 v2's relay targets (documentation-only addresses), as OPEN would carry them. */
    fun x1Targets(): List<PipeTarget> {
        val t = x1.getJSONObject("targets")
        val relay = t.getJSONObject("relay")
        val cancelled = t.getJSONObject("relay_cancelled")
        val v4 = java.net.InetAddress.getByName(relay.getString("ipv4")).address
        val v6 = java.net.InetAddress.getByName(cancelled.getString("ipv6")).address
        return listOf(
            PipeTarget.fromWire(relay.getInt("address_type"), v4, 0, v4.size, relay.getInt("port"))!!,
            PipeTarget.fromWire(cancelled.getInt("address_type"), v6, 0, v6.size, cancelled.getInt("port"))!!,
        )
    }

    /** The RNG patterns X1's phone draws: the secure nonce, then the pipe HELLO_ACK nonce (no PING here). */
    fun random(): FakeRandom = FakeRandom(hex(x1.getString("phone_nonce_hex")), hex(x1.getJSONObject("pipe_nonces").getString("phone_hex")))

    fun strings(a: JSONArray): List<String> = List(a.length()) { a.getString(it) }
}

/** One fixture frame (X1 v2 or X2 v2), decoded field by field. */
class FxFrame(o: JSONObject) {
    val i = o.getInt("i")
    val t = o.getLong("t_ms")
    val fromP4 = o.getString("dir") == "p4_to_phone"
    val att: String = o.getString("att")
    val kind: String = o.getString("kind")
    val value: ByteArray = hex(o.getString("value_hex"))
    val note: String = o.optString("note")
    val counter: Long? = if (o.has("counter")) o.getLong("counter") else null
    val op: String? = o.optString("op").ifEmpty { null }
    val stream: Int? = if (o.has("stream")) o.getInt("stream") else null
    val cls: String? = o.optString("class").ifEmpty { null }
    val seq: Long? = if (o.has("seq")) o.getLong("seq") else null
    val flags: Int? = if (o.has("flags")) o.getInt("flags") else null
    val body: ByteArray? = if (o.has("body_hex")) hex(o.getString("body_hex")) else null
    val inner: ByteArray? = if (o.has("inner_hex")) hex(o.getString("inner_hex")) else null
    override fun toString(): String = "frame $i (${if (fromP4) "P4" else "phone"} $kind${op?.let { " $it" } ?: ""}${stream?.let { " s$it" } ?: ""} @${t}ms)"
}

/** The outer counter of a secure DATA value (u64 big-endian after the type byte). */
fun counterOf(value: ByteArray): Long {
    var c = 0L
    for (k in 1..8) c = (c shl 8) or (value[k].toLong() and 0xff)
    return c
}

/**
 * Android's phone side for one admitted session, wired exactly as [PipeEngine] wires its parts,
 * driven on a virtual clock (the engine's diagnostics hooks are left out; they send nothing):
 *
 *  - `begin` + `subscribed` ([subscribe]): a fresh [PipeSecureChannel] whose HELLO is the first
 *    value; the engine ticker runs every [PipeEngine.TICK_MS] from `begin`.
 *  - RX (`rxLocked`, [write]): the channel answers HELLO_ACK with CONFIRM; CONFIRM_ACK creates the
 *    [PipeSession] at P = V − 25 with the engine's hooks: its flag byte from the gate ([relayEnabled],
 *    [destination] and [vpn] give RELAY_ON, [consoleWanted] gives CONSOLE_WANTED), its relay
 *    admission (16 / allowlist 4 / VPN 5), and the console path through a [DispatchingConnector]
 *    to a real [ConsoleEndpoint] (published to [onConsole], its events recorded per stream in
 *    [consoleEvents]). Each DATA plaintext goes to `PipeSession.receive` at the current time.
 *  - Send opportunities (`pump`): after every event, the next submission no sooner than
 *    [PipeEngine.NOTIFY_INTERVAL_MS] after the previous (completions arrive at once), and, when
 *    idle, one more at the session's [PipeSession.nextDue]; inner frames ≤ P, values ≤ V, sealed
 *    by the channel and `accept`ed when submitted.
 *  - Timers (`tick`): the 4.5 s handshake cap, then `PipeSession.tick`.
 *  - Teardown (`terminateLocked`): a failure after HELLO_ACK (or a version mismatch before it) sends
 *    the session's failure frame, sealed, as the last value when the engine would (an inner
 *    protocol failure or a cancellation, never a crypto one); [pause] is the lifecycle's RESET 18.
 *  - TCP side (`StreamIo`): [connect] is `connected()`, [tcpRead]/[tcpEof] are the reader thread,
 *    and with [readsAtOnce] the relay socket reads every DATA byte as it arrives, before the send
 *    opportunity that DATA causes (X1's phone rule: it "reads every DATA byte at once"), into [relay].
 *
 * Events at one instant run in this order: the P4 value (or the application input) first, then
 * the send opportunity it causes; timers due at that same instant run after it, as the fixture's
 * phone also reads before it decides.
 */
class V2Phone(
    val mtu: Int,
    psk: ByteArray,
    privateKey: ByteArray,
    val random: FakeRandom,
    start: Long,
    private val allow: List<PipeTarget>,
) {
    class Sent(val at: Long, val value: ByteArray, val inner: ByteArray?, val p4Before: Int)

    val valueLimit = PipeWire.valueLimit(mtu)
    val frameLimit = PipeWire.frameLimit(mtu)
    val channel = PipeSecureChannel(psk, random, privateKey)
    var session: PipeSession? = null
        private set
    var now = start
        private set
    val sent = ArrayList<Sent>()
    /** P4 values delivered so far (for the interleaving of [sent]). */
    var delivered = 0
        private set
    val admitted = ArrayList<PipeTarget>()
    val outcomes = ArrayList<String>()
    val streamEnds = ArrayList<PipeSession.StreamEnd>()
    val relay = HashMap<Int, ByteArrayOutputStream>()
    var ended: String? = null
        private set
    var endError: PipeError? = null
        private set

    /** The relay sockets read every DATA byte as it arrives, before the send opportunity it causes (X1's phone). */
    var readsAtOnce = true

    // The gate (PipeRuntime's in the app).
    var relayEnabled = true
    var destination = true
    var vpn = true
    var consoleWanted = true
        private set

    /** Every console handle as published (null = cleared), in order. */
    val published = ArrayList<ConsoleStreamHandle?>()
    /** Console events by stream id, as the endpoint's listener received them ("closed:<reason>" last). */
    val consoleEvents = LinkedHashMap<Int, MutableList<String>>()
    /** Raw console events by stream id, for content checks. */
    val consoleRaw = LinkedHashMap<Int, MutableList<ConsoleEvent>>()
    var console: ConsoleEndpoint? = null
        private set

    private val origin = start
    private var nextTick = start + PipeEngine.TICK_MS
    private var handshakeTx: ByteArray? = null
    private var subscribedAt = 0L
    private var lastSubmitAt = Long.MIN_VALUE / 2
    private var pumpAt: Long? = null
    private var wakeAt: Long? = null
    private val frame = ByteArray(PipeWire.VALUE_CAP)
    private val flushes = LinkedHashSet<ConsoleEndpoint>()
    private val dispatch = DispatchingConnector { _, _ -> throw AssertionError("no TCP connect in the replay") }

    private val gate = object {
        fun relayAvailable() = relayEnabled && destination
        fun relayOn() = relayAvailable() && vpn
    }

    private val link = object : ConsoleEndpoint.Link {
        override fun write(session: Long, id: Int, record: ByteArray): SendResult {
            val s = this@V2Phone.session ?: return SendResult.CLOSED
            val ep = console?.takeIf { it.streamId == id } ?: return SendResult.CLOSED
            val r = s.consoleWrite(id, record, 0, record.size)
            if (r == SendResult.NO_CREDIT) ep.noCreditLocked()
            changed()
            return r
        }

        override fun close(session: Long, id: Int) {
            val s = this@V2Phone.session ?: return
            s.closeConsole(id)
            console?.takeIf { it.streamId == id }?.let { endConsole(it, null) }
            changed()
        }
    }

    /** The relative time, for messages. */
    val elapsed: Long get() = now - origin

    /** The CCCD enable was answered: HELLO goes out at once. */
    fun subscribe() {
        handshakeTx = channel.hello()
        subscribedAt = now
        changed()
    }

    /** One RX write command. Returns the decrypted inner frame and the session's verdict (null in the handshake). */
    fun write(value: ByteArray): Pair<ByteArray?, PipeSession.Rx?> {
        check(ended == null) { "write after the session ended: $ended" }
        delivered++
        var plain: ByteArray? = null
        var verdict: PipeSession.Rx? = null
        when (val r = channel.receive(value)) {
            is PipeSecureChannel.Rx.Reply ->
                if (session == null && handshakeTx == null) handshakeTx = r.value else end("unexpected handshake reply", PipeError.BAD_PROTOCOL, reset = false)
            PipeSecureChannel.Rx.Established ->
                if (session == null) session = newSession() else end("second CONFIRM_ACK", PipeError.BAD_PROTOCOL, reset = false)
            is PipeSecureChannel.Rx.Data -> {
                val s = session
                if (s == null) end("DATA before CONFIRM_ACK", PipeError.BAD_PROTOCOL, reset = false) else {
                    plain = r.plaintext.copyOf()
                    verdict = s.receive(r.plaintext, r.plaintext.size, now)
                    if (s.state == PipeSession.State.FAILED) end("session failed: ${s.error}", s.error, reset = true)
                    // X1's relay socket reads every byte as it arrives: before the opportunity it causes.
                    else if (readsAtOnce) for (st in s.streams) if (!st.console && st.downBuffered > 0) consume(st.id)
                }
            }
            is PipeSecureChannel.Rx.Rejected -> end("REJECT ${r.reason}", PipeError.NOT_AUTHORIZED, reset = false)
            PipeSecureChannel.Rx.Invalid -> end("channel refused the value", PipeError.BAD_PROTOCOL, reset = false)
        }
        changed()
        return plain to verdict
    }

    private fun newSession() = PipeSession(
        maxFrame = frameLimit,
        now = now,
        admit = { t ->
            admitted += t
            when {
                !gate.relayAvailable() -> PipeError.SERVICE_OFF
                t !in allow -> PipeError.TARGET_DENIED
                !vpn -> PipeError.VPN_UNAVAILABLE
                else -> null
            }
        },
        random = random,
        outcome = { what, error, _ -> outcomes += "$what${error?.let { ":$it" } ?: ""}" },
        streamEnd = { e ->
            streamEnds += e
            if (e.console) console?.takeIf { it.streamId == e.id }?.let { endConsole(it, e.closeReason) }
        },
        flags = { (if (gate.relayOn()) PipeWire.PHONE_RELAY_ON else 0) or (if (consoleWanted) PipeWire.PHONE_CONSOLE_WANTED else 0) },
        consoleOpened = { id, type, port ->
            val ep = dispatch.console(type, port, 1L, id, link)
            if (ep != null) {
                console = ep
                published += ep
                val events = consoleEvents.getOrPut(id) { ArrayList() }
                val raw = consoleRaw.getOrPut(id) { ArrayList() }
                ep.setListener(object : ConsoleStreamListener {
                    override fun onEvent(event: ConsoleEvent) {
                        raw += event
                        events += describe(event)
                    }
                    override fun onCreditAvailable() {
                        events += "credit"
                    }
                    override fun onClosed(reason: Int?) {
                        events += "closed:$reason"
                    }
                })
            }
            ep != null
        },
        consoleData = { id, b, off, n ->
            val ep = console?.takeIf { it.streamId == id }
            if (ep == null) true else {
                flushes += ep
                ep.receiveLocked(b, off, n)
            }
        },
    )

    private fun endConsole(ep: ConsoleEndpoint, reason: Int?) {
        ep.endLocked(reason)
        flushes += ep
        if (console === ep) {
            console = null
            published += null
        }
    }

    fun connect(id: Int) {
        assertTrue("connected($id) refused", session!!.connected(id, now))
        changed()
    }

    fun tcpRead(id: Int, bytes: ByteArray) {
        assertEquals("TCP read on stream $id", bytes.size, session!!.tcpRead(id, bytes, 0, bytes.size))
        changed()
    }

    fun tcpEof(id: Int) {
        session!!.tcpEof(id)
        changed()
    }

    /** The relay socket accepts everything buffered on stream [id]. */
    fun relayReads(id: Int) {
        consume(id)
        changed()
    }

    private fun consume(id: Int) {
        val s = session ?: return
        val count = s.find(id)?.downBuffered ?: 0
        if (count == 0) return
        val buf = ByteArray(count)
        assertEquals(count, s.downPeek(id, buf))
        s.downConsumed(id, count)
        relay.getOrPut(id) { ByteArrayOutputStream() }.write(buf)
    }

    /** Writes raw bytes into the console stream, as the endpoint's sends do (for a record no encoder makes). */
    fun consoleRaw(id: Int, bytes: ByteArray): SendResult {
        val r = session!!.consoleWrite(id, bytes, 0, bytes.size)
        changed()
        return r
    }

    /** The app changes CONSOLE_WANTED; the engine's [PipeEngine.flagsChanged] offers a send opportunity. */
    fun setConsoleWanted(wanted: Boolean) {
        consoleWanted = wanted
        changed()
    }

    /**
     * Relay forwarding goes off as a relay OPEN crosses the switch: the gate flips and the relay
     * streams end with 16 (as [PipeEngine.relayOff] does), but the OPEN that follows is taken before
     * the next send opportunity, as the engine thread may take an OPEN queued ahead of the pump.
     */
    fun relayOffCrossing() {
        relayEnabled = false
        val s = session ?: return
        for (st in s.streams) if (st.live && !st.console) s.resetStream(st.id, PipeError.SERVICE_OFF)
    }

    /** CONSOLE_WANTED falls as a console OPEN crosses the change: no send opportunity before the OPEN is taken. */
    fun consoleUnwantedCrossing() {
        consoleWanted = false
    }

    /** The VPN goes down as a relay OPEN crosses it (its routes are re-checked later). */
    fun vpnDownCrossing() {
        vpn = false
    }

    /** A local stream reset (the path a malformed console record takes: RESET 1). */
    fun resetStream(id: Int, error: PipeError) {
        session!!.resetStream(id, error)
        changed()
    }

    /** The app lifecycle stops the link: the engine's cancel(PAUSED), whose RESET 18 is the last value. */
    fun pause() {
        val s = session ?: return
        s.fail(PipeError.PAUSED)
        end("paused", PipeError.PAUSED, reset = true)
    }

    /** Runs the engine's ticker, pumps and wakes up to [t] (exclusive), in time order. */
    fun advanceTo(t: Long) {
        require(t >= now) { "the phone clock never goes back ($now -> $t)" }
        while (true) {
            val next = listOfNotNull(pumpAt, wakeAt, nextTick).minOrNull()!!
            if (next >= t) break
            now = next
            when (next) {
                pumpAt -> pump()
                wakeAt -> { wakeAt = null; pump() }
                else -> tick()
            }
        }
        now = t
    }

    /** Lets the clock run [ms] more (timers due at the end included). */
    fun runFor(ms: Long) = advanceTo(now + ms + 1)

    private fun changed() {
        if (pumpAt == null || pumpAt!! > now) pumpAt = now
        while (pumpAt.let { it != null && it <= now }) pump()
        flushConsole()
    }

    private fun flushConsole() {
        val f = flushes.toList()
        flushes.clear()
        f.forEach { it.flush() }
    }

    private fun tick() {
        nextTick += PipeEngine.TICK_MS
        if (ended != null) return
        val s = session
        if (s == null) {
            if (subscribedAt > 0 && now - subscribedAt >= PipeEngine.HANDSHAKE_MS) end("handshake expired", PipeError.DEADLINE, reset = false)
            return
        }
        s.tick(now)
        if (s.state == PipeSession.State.FAILED) {
            end("session failed: ${s.error}", s.error, reset = true)
            return
        }
        changed()
    }

    private fun pump() {
        pumpAt = null
        if (ended != null) return
        val gapEnd = lastSubmitAt + PipeEngine.NOTIFY_INTERVAL_MS
        if (now < gapEnd) {
            pumpAt = gapEnd
            return
        }
        var inner: ByteArray? = null
        val s = session
        val value = if (s == null) {
            handshakeTx?.also { handshakeTx = null } ?: return
        } else {
            val n = s.peek(frame, now)
            if (s.state == PipeSession.State.FAILED) {
                end("session failed: ${s.error}", s.error, reset = true)
                return
            }
            if (n == 0) {
                val due = s.nextDue(now)
                if (due != Long.MAX_VALUE) {
                    val at = maxOf(due, now + 1)
                    if (wakeAt == null || at < wakeAt!!) wakeAt = at
                }
                return
            }
            if (n > frameLimit) return end("inner frame of $n B over P = $frameLimit", PipeError.BAD_PROTOCOL, reset = false)
            inner = frame.copyOf(n)
            channel.seal(inner) ?: return end("TX counter exhausted", PipeError.NO_RESOURCES, reset = false)
        }
        if (value.size > valueLimit) return end("value of ${value.size} B over V = $valueLimit", PipeError.BAD_PROTOCOL, reset = false)
        s?.accept()
        // Console DATA left the ring: a send refused for room may try again (the engine's roomLocked).
        console?.let { ep -> if ((s?.consoleSpace(ep.streamId) ?: 0) > 0) { ep.roomLocked(); flushes += ep } }
        sent += Sent(now, value, inner, delivered)
        lastSubmitAt = now
        // The completion arrives at once: the next opportunity is when the gap ends.
        pumpAt = now + PipeEngine.NOTIFY_INTERVAL_MS
    }

    /**
     * The engine's terminateLocked: the first reason wins; the failure frame (stream-0 RESET, or
     * the version signal) is sealed and sent as the last value only when [reset] allows it, the
     * channel is up and the session had sent HELLO_ACK (or found a version mismatch).
     */
    private fun end(why: String, error: PipeError?, reset: Boolean) {
        if (ended != null) return
        val s = session
        if (s != null && s.state != PipeSession.State.FAILED) s.fail(error ?: PipeError.CANCELLED)
        console?.let { endConsole(it, null) }
        if (reset && s != null && channel.state == PipeSecureChannel.State.ESTABLISHED && (s.helloAckSent || s.versionMismatch)) {
            val n = s.failureFrame(frame)
            if (n in PipeWire.HEADER..frameLimit) {
                val inner = frame.copyOf(n)
                channel.seal(inner)?.takeIf { it.size <= valueLimit }?.let { sent += Sent(maxOf(now, lastSubmitAt + PipeEngine.NOTIFY_INTERVAL_MS), it, inner, delivered) }
            }
        }
        ended = why
        endError = s?.error ?: error
        pumpAt = null
        wakeAt = null
        flushConsole()
    }

    companion object {
        /** A console event, short: type and size (content checks use [consoleRaw]). */
        fun describe(e: ConsoleEvent): String = when (e) {
            is ConsoleEvent.Info -> "INFO ${e.json.toByteArray().size}"
            is ConsoleEvent.Text -> "TEXT ${e.message.toByteArray().size}"
            is ConsoleEvent.Blob -> "BLOB ${e.bytes.size}"
            is ConsoleEvent.Card -> "CARD ${e.json.toByteArray().size}"
            is ConsoleEvent.Mirror -> "MIRROR ${e.text.toByteArray().size}"
            ConsoleEvent.Abort -> "ABORT"
        }
    }
}
