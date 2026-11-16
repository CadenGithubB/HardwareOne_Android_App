package com.hardwareone.console.pipe

import com.hardwareone.console.pipe.PipeWire.CONSOLE_SLOT
import com.hardwareone.console.pipe.PipeWire.CONTROL_CAP
import com.hardwareone.console.pipe.PipeWire.CONTROL_QUEUE
import com.hardwareone.console.pipe.PipeWire.FIRST
import com.hardwareone.console.pipe.PipeWire.HEADER
import com.hardwareone.console.pipe.PipeWire.LAST
import com.hardwareone.console.pipe.PipeWire.MAX_STREAMS
import com.hardwareone.console.pipe.PipeWire.MIN_VALUE
import com.hardwareone.console.pipe.PipeWire.RELAY_SLOTS
import com.hardwareone.console.pipe.PipeWire.U32_MAX
import com.hardwareone.console.pipe.PipeWire.VALUE_CAP
import com.hardwareone.console.pipe.PipeWire.VERSION
import com.hardwareone.console.pipe.PipeWire.WINDOW
import com.hardwareone.console.pipe.PipeWire.get16
import com.hardwareone.console.pipe.PipeWire.get32
import com.hardwareone.console.pipe.PipeWire.put16
import com.hardwareone.console.pipe.PipeWire.put32

/**
 * The phone's half of the phone link, inner protocol v2 (firmware-009 §5.1): a pure, bounded
 * protocol and stream-state owner for ONE authenticated session. No Bluetooth, crypto, sockets,
 * threads or clocks: the engine decrypts each secure DATA value into one inner frame, calls every
 * method under a single lock and passes `now` in milliseconds. The session is created when
 * CONFIRM_ACK verifies, so its HELLO deadline starts there, and a fresh connection gets a fresh
 * instance: nothing (sequence numbers, stream IDs, buffers, flags) survives a reconnect.
 *
 * Storage is fixed at construction: three stream slots by class (0–1 relay, 2 the console) with
 * one 4 KiB ring per direction, twelve control-message descriptors and one 272-byte reassembly
 * buffer. Peer-supplied lengths never size an allocation.
 *
 * Streams. A relay OPEN (address types 1–3) is admitted in the agreed order, relay off → 16, no
 * free relay slot → 9, then [admit] (allowlist → 4, VPN → 5, connect cap → 10), and becomes a TCP
 * connect. A console OPEN (type 4, never a socket) is checked in firmware-009 §6.2 #4's order and
 * answered at once with OPEN_OK 4096: its DATA goes to [consoleData] as it arrives (consumed at
 * once, so the P4's credit never waits on the app) and its outbound records are written with
 * [consoleWrite]. The phone ends its relay streams with RESET (terminal, no ACK) or FIN after TCP
 * EOF, and ends the console with RESET 1 (a malformed record) or CLOSE 0 ([closeConsole]). It never
 * opens streams, retransmits, or revives a retired stream ID. A device CLOSE is bounded by class
 * only on ids the phone still tracks as live (relay 0..1, console 0..5); any CLOSE 0..5 on an id
 * it refused, reset or retired gets CLOSE_ACK (§6.2 #2).
 *
 * Send opportunities. Every [peek] first applies the phone's timed rules exactly as X1 v2 models
 * them (erratum 5): LINK_STATE on a change of [flags] (or forced after a refusal with 16 or the
 * phone's console CLOSE), at most one queued per second from queue time and an unsent one
 * overwritten in place; FIN after a relay's TCP EOF drained; CREDIT consumed + 4096 once that is
 * 512 B past the last grant or 100 ms after it; the relay PING after 5 s without a device frame
 * while a relay stream is open. Control frames then go first, in order; DATA runs round-robin
 * over the relay slots with the console taking one frame in four while both have data. [nextDue]
 * tells the engine when the next timed rule falls due. CREDIT, LINK_STATE and PONG are coalesced
 * in place; a 13th queued message ends the session with NO_RESOURCES.
 *
 * A device whose inner HELLO (any frame before READY) carries another inner version fails the
 * session UNSUPPORTED_VERSION and sets [versionMismatch]; [failureFrame] is then exactly
 * [PipeWire.VERSION_SIGNAL] (a v1-header stream-0 RESET 2 at sequence 0), which the engine sends
 * as the phone's first and only inner frame.
 */
class PipeSession(
    /** Largest inner frame the secure channel carries, P = V - 25; HELLO_ACK may choose less. */
    maxFrame: Int,
    now: Long,
    /**
     * Decides a relay OPEN before any DNS/TCP: [PipeError.SERVICE_OFF] when relay forwarding is off
     * or has no destination (refused ahead of BUSY), else the allowlist, VPN and connect-cap
     * checks. null = go ahead and connect. Never asked about a console OPEN.
     */
    private val admit: (PipeTarget) -> PipeError?,
    /** Fills the array from a cryptographic RNG (phone nonce, PING cookies). */
    private val random: (ByteArray) -> Unit,
    /** Per-stream outcomes for diagnostics (F3): what ended, how, and when its OPEN arrived. */
    private val outcome: (Outcome, PipeError?, Long) -> Unit = { _, _, _ -> },
    /** Every stream leaving the session, for the qualification log (row 10) and the console's end. */
    private val streamEnd: (StreamEnd) -> Unit = {},
    /** The phone's flag byte ([PipeWire.PHONE_RELAY_ON] | [PipeWire.PHONE_CONSOLE_WANTED]), read at HELLO and every send opportunity. */
    private val flags: () -> Int = { 0 },
    /**
     * A console OPEN passed every check: bind its endpoint before OPEN_OK is queued, given the
     * OPEN's own address type and port to check again. false = it cannot be served (refused 17).
     */
    private val consoleOpened: (id: Int, type: Int, port: Int) -> Boolean = { _, _, _ -> true },
    /** Console DATA, handed over as it arrives. false = a malformed record: the stream gets RESET 1. */
    private val consoleData: (id: Int, b: ByteArray, off: Int, n: Int) -> Boolean = { _, _, _, _ -> true },
) {
    /** A stream outcome: the phone's OPEN_ERR or RESET, or the device's RESET or CLOSE. */
    enum class Outcome { OPEN_ERR, LOCAL_RESET, PEER_RESET, PEER_CLOSE }

    /**
     * A stream that is gone. [how] is `close:<reason>`, `reset:<code>` (either side; [byPeer]),
     * `open_err:<code>` or `session_end`. Byte counts are DATA body bytes; no target or content.
     * [console]: the console slot; [closeReason]: the device's CLOSE reason, when it closed it.
     */
    class StreamEnd(
        val id: Int,
        val openedAt: Long,
        val okSubmitted: Boolean,
        val how: String,
        val byPeer: Boolean,
        val bytesToDevice: Long,
        val bytesFromDevice: Long,
        val console: Boolean = false,
        val closeReason: Int? = null,
    )

    enum class State { AWAIT_HELLO, READY, FAILED }
    /** CLOSING: the phone's console CLOSE is queued or sent and its CLOSE_ACK is due. */
    enum class StreamState { FREE, CONNECTING, OPEN, CLOSING }
    enum class Rx { ACCEPTED, BAD_LENGTH, REJECTED }

    class Stream internal constructor(
        /** The slot's class, fixed: slot [CONSOLE_SLOT] is the console, the others relay. */
        val console: Boolean,
    ) {
        var id = 0
            internal set
        var state = StreamState.FREE
            internal set
        var target: PipeTarget? = null
            internal set
        /** TCP → device bytes (relay) or console records (console) waiting to be sent as DATA. */
        internal val up = ByteRing(WINDOW)
        /** Device → TCP bytes waiting for the socket writer (relay only; the console reads at once). */
        internal val down = ByteRing(WINDOW)
        /** DATA body bytes submitted to the device / its cumulative allowance for them. */
        var sent = 0L
            internal set
        var peerLimit = 0L
            internal set
        /** DATA body bytes received from the device / accepted by TCP writes / granted to it. */
        var received = 0L
            internal set
        var consumed = 0L
            internal set
        var receiveLimit = 0L
            internal set
        internal var queuedLimit = 0L
        internal var creditAt = 0L
        internal var openedAt = 0L
        /** OPEN_OK has been submitted; until then the device may only CLOSE or RESET. */
        internal var okSubmitted = false
        var peerFin = false
            internal set
        var tcpEof = false
            internal set
        internal var finQueued = false
        internal var outputShut = false
        val live: Boolean get() = state != StreamState.FREE
        val upBuffered: Int get() = up.size
        val downBuffered: Int get() = down.size

        internal fun reset() {
            id = 0; state = StreamState.FREE; target = null
            up.clear(); down.clear()
            sent = 0; peerLimit = 0; received = 0; consumed = 0; receiveLimit = 0
            queuedLimit = 0; creditAt = 0; openedAt = 0
            okSubmitted = false; peerFin = false; tcpEof = false; finQueued = false; outputShut = false
        }
    }

    private class Message {
        var op = PipeOp.RESET
        var id = 0
        var len = 0
        var offset = 0
        val body = ByteArray(CONTROL_CAP)
    }

    var state = State.AWAIT_HELLO
        private set
    var error: PipeError? = null
        private set
    /** True when the device ended the session with RESET on stream 0 (nothing to send back). */
    var failedByPeer = false
        private set
    /** Current max inner frame: the local limit until HELLO_ACK, then the negotiated one. */
    var value: Int = maxFrame
        private set
    /** HELLO_ACK has been accepted by the stack (the phone's local readiness, nothing more). */
    var helloAckSent = false
        private set
    /**
     * The device's inner HELLO came under an inner version other than [VERSION] (any frame in
     * AWAIT_HELLO): the session failed UNSUPPORTED_VERSION before any HELLO_ACK, so its
     * [failureFrame] is the version signal. A version error after READY is an ordinary failure
     * and leaves this false.
     */
    var versionMismatch = false
        private set
    /** OPENs the device sent in this session, admitted or refused (evidence of its progress). */
    var opens = 0
        private set
    /** The device's pipe HELLO nonce, as on the wire: the session's `corr` in both sides' logs. */
    var deviceNonce: ByteArray? = null
        private set
    /** The P4's flag byte from its HELLO and latest LINK_STATE ([PipeWire.P4_CONSOLE_OFFERED]); null before READY. */
    var peerFlags: Int? = null
        private set
    /** The phone's flag byte as last announced (HELLO_ACK or a queued LINK_STATE); null before READY. */
    var announcedFlags: Int? = null
        private set
    var txSequence = 0L
        private set
    var rxSequence = 0L
        private set
    /** Slots by class: [0, RELAY_SLOTS) relay, [CONSOLE_SLOT] the console. */
    val streams = Array(MAX_STREAMS) { Stream(console = it == CONSOLE_SLOT) }

    private var highestId = 0
    private val startedAt = now
    private var lastRx = now
    private var lastNow = now
    private var pingPending = false
    private var pingAt = 0L
    private var pingCookie = 0L
    /** One accepted relay DATA frame after another while the console waited: its turn comes at 3. */
    private var relayTurns = 0

    private var sentFlags = 0
    private var linkStateSent = false
    private var linkStateAt = 0L
    /** A LINK_STATE is owed whatever the flags (after a refusal with 16 or the phone's console CLOSE). */
    private var linkStateForced = false

    private val messages = Array(CONTROL_QUEUE) { Message() }
    private var front = 0
    private var count = 0
    private var round = 0

    private val packet = ByteArray(VALUE_CAP)
    private var packetSize = 0
    private var pending = false
    private var pendingControl = false

    private val assembly = ByteArray(CONTROL_CAP)
    private var assembling = false
    private var assemblyOp = PipeOp.RESET
    private var assemblyId = 0
    private var assemblySize = 0
    private var assemblyAt = 0L

    init {
        if (value < MIN_VALUE || value > VALUE_CAP) fail(PipeError.BAD_PROTOCOL)
    }

    /** Live relay streams (the console is counted apart: it never holds the relay's resources). */
    val liveStreams: Int get() = (0 until RELAY_SLOTS).count { streams[it].live }
    /** The console stream while it is open (not closing), else null. */
    val consoleStream: Stream? get() = streams[CONSOLE_SLOT].takeIf { it.state == StreamState.OPEN }
    val queuedControl: Int get() = count
    /** The P4 offers the console (its CONSOLE_OFFERED bit); null before READY. */
    val consoleOffered: Boolean? get() = peerFlags?.let { (it and PipeWire.P4_CONSOLE_OFFERED) != 0 }

    fun find(id: Int): Stream? = if (id == 0) null else streams.firstOrNull { it.id == id && it.live }

    // ---- Device → phone -------------------------------------------------------------------

    /**
     * Validates and takes one RX value. ACCEPTED means the frame is copied into owned state and
     * the write may be acknowledged. Anything else has already failed the whole session.
     */
    fun receive(frame: ByteArray, size: Int, now: Long): Rx {
        if (state == State.FAILED) return Rx.REJECTED
        lastNow = now
        if (size < HEADER || size > frame.size || size > value || get16(frame, 8) != size - HEADER) {
            fail(PipeError.BAD_PROTOCOL)
            return Rx.BAD_LENGTH
        }
        if (frame[0].toInt() != VERSION) {
            // Nothing has gone out before HELLO_ACK, so the version signal can still be our first frame.
            if (state == State.AWAIT_HELLO) versionMismatch = true
            return reject(PipeError.UNSUPPORTED_VERSION)
        }
        if (frame[11].toInt() != 0 || get32(frame, 4) != rxSequence || rxSequence == U32_MAX) return reject(PipeError.BAD_PROTOCOL)
        rxSequence++
        lastRx = now
        val op = PipeOp.of(frame[1].toInt() and 0xff) ?: return reject(PipeError.BAD_PROTOCOL)
        val id = get16(frame, 2)
        val n = size - HEADER
        val flags = frame[10].toInt() and 0xff

        if (op == PipeOp.DATA) {
            if (flags != 0 || assembling || n == 0 || id == 0 || state != State.READY) return reject(PipeError.BAD_PROTOCOL)
            val s = find(id) ?: return if (retired(id)) Rx.ACCEPTED else reject(PipeError.BAD_PROTOCOL)
            // Sent before the device saw our CLOSE: within the close, nothing to keep.
            if (s.state == StreamState.CLOSING) return Rx.ACCEPTED
            if (s.state != StreamState.OPEN || !s.okSubmitted || s.peerFin) return reject(PipeError.BAD_PROTOCOL)
            if (s.received + n > s.receiveLimit) return reject(PipeError.FLOW_VIOLATION)
            if (s.console) {
                // Read at once: the console's credit never waits on the app (§6.2 #5).
                s.received += n
                s.consumed += n
                if (!consoleData(id, frame, HEADER, n)) resetStream(id, PipeError.BAD_PROTOCOL)
                return Rx.ACCEPTED
            }
            if (n > s.down.space) return reject(PipeError.FLOW_VIOLATION)
            s.down.push(frame, HEADER, n)
            s.received += n
            return Rx.ACCEPTED
        }

        // Control: FIRST [continuation…] LAST, contiguous, one buffer, same opcode and stream.
        if (flags and (FIRST or LAST).inv() != 0) return reject(PipeError.BAD_PROTOCOL)
        if (flags == 0 && !assembling) return reject(PipeError.BAD_PROTOCOL)
        if (n == 0 && flags != (FIRST or LAST)) return reject(PipeError.BAD_PROTOCOL)
        if (flags and FIRST != 0) {
            if (assembling) return reject(PipeError.BAD_PROTOCOL)
            assembling = true; assemblyOp = op; assemblyId = id; assemblySize = 0; assemblyAt = now
        }
        // An orphan LAST (or continuation) never joins a finished message's leftovers.
        if (!assembling || op != assemblyOp || id != assemblyId || n > CONTROL_CAP - assemblySize) return reject(PipeError.BAD_PROTOCOL)
        System.arraycopy(frame, HEADER, assembly, assemblySize, n)
        assemblySize += n
        if (flags and LAST == 0) return Rx.ACCEPTED
        assembling = false
        return if (control(op, id, assembly, assemblySize, now)) Rx.ACCEPTED else Rx.REJECTED
    }

    private fun control(op: PipeOp, id: Int, b: ByteArray, n: Int, now: Long): Boolean {
        if (id == 0) {
            when {
                op == PipeOp.RESET && n == 2 && PipeError.of(get16(b, 0)) != null -> {
                    failedByPeer = true
                    return fail(PipeError.of(get16(b, 0))!!)
                }
                op == PipeOp.HELLO && state == State.AWAIT_HELLO -> return hello(b, n)
                // Answered at once; an unsent PONG takes the newest cookie.
                op == PipeOp.PING && n == 4 && state == State.READY -> return queue(PipeOp.PONG, 0, b, 4)
                op == PipeOp.PONG && n == 4 && state == State.READY && pingPending && get32(b, 0) == pingCookie -> {
                    pingPending = false
                    return true
                }
                // A full snapshot of the P4's flags; it asks for no answer, so no rate is enforced.
                op == PipeOp.LINK_STATE && n == 4 && state == State.READY && (get32(b, 0) and PipeWire.P4_FLAG_MASK.toLong().inv()) == 0L -> {
                    peerFlags = b[0].toInt() and 0xff
                    return true
                }
            }
            return fail(PipeError.BAD_PROTOCOL)
        }
        if (state != State.READY) return fail(PipeError.BAD_PROTOCOL)
        val valid = when (op) {
            PipeOp.OPEN -> n >= 8 && n == 8 + (b[7].toInt() and 0xff)
            PipeOp.CREDIT, PipeOp.FIN -> n == 4
            PipeOp.CLOSE -> n == 2
            PipeOp.CLOSE_ACK -> n == 0
            PipeOp.RESET -> n == 2 && PipeError.of(get16(b, 0)) != null
            else -> false
        }
        if (!valid) return fail(PipeError.BAD_PROTOCOL)
        if (op == PipeOp.OPEN) return open(id, b, n, now)

        val s = find(id)
        // CLOSE reasons by class, only for ids still tracked as live: a relay 0..1, the console
        // 0..5; an id refused, reset or retired 0..5 (§6.2 #2), as the P4 bounds ours.
        if (op == PipeOp.CLOSE && get16(b, 0) > (if (s != null && !s.console) 1 else 5)) return fail(PipeError.BAD_PROTOCOL)
        // The console has no TCP end to report.
        if (op == PipeOp.FIN && s != null && s.console) return fail(PipeError.BAD_PROTOCOL)
        if (s == null) {
            // IDs are never reused: a retired stream's late frames are discarded (a late CLOSE is
            // still acknowledged); a frame for an ID never opened is a session error.
            if (id > highestId) return fail(PipeError.BAD_PROTOCOL)
            return if (op == PipeOp.CLOSE) queue(PipeOp.CLOSE_ACK, id, b, 0) else true
        }
        when (op) {
            PipeOp.CLOSE -> {
                val reason = get16(b, 0)
                outcome(Outcome.PEER_CLOSE, null, s.openedAt)
                record(s, "close:$reason", byPeer = true, closeReason = if (s.state == StreamState.CLOSING) null else reason)
                end(s)
                return queue(PipeOp.CLOSE_ACK, id, b, 0)
            }
            PipeOp.RESET -> {
                outcome(Outcome.PEER_RESET, PipeError.of(get16(b, 0)), s.openedAt)
                record(s, "reset:${get16(b, 0)}", byPeer = true)
                end(s)
                return true
            }
            else -> {}
        }
        if (s.state == StreamState.CLOSING) {
            // Our console CLOSE is out: its CLOSE_ACK retires the id; CREDIT that crossed it is moot.
            if (op == PipeOp.CLOSE_ACK) {
                record(s, "close:0", byPeer = false)
                end(s)
            }
            return true
        }
        if (s.state != StreamState.OPEN || !s.okSubmitted) return fail(PipeError.BAD_PROTOCOL)
        when (op) {
            PipeOp.CREDIT -> {
                val limit = get32(b, 0)
                if (limit < s.peerLimit || limit > s.sent + WINDOW) return fail(PipeError.FLOW_VIOLATION)
                s.peerLimit = limit
                return true
            }
            PipeOp.FIN -> {
                if (s.peerFin || get32(b, 0) != s.received) return fail(PipeError.BAD_PROTOCOL)
                s.peerFin = true
                return true
            }
            else -> return fail(PipeError.BAD_PROTOCOL) // CLOSE_ACK for a stream the phone did not close
        }
    }

    private fun hello(b: ByteArray, n: Int): Boolean {
        // v2 offers exactly three streams and a P4 flag byte with only CONSOLE_OFFERED defined.
        if (n != 12 || !nonzero(b, 0, 8) || (b[8].toInt() and 0xff) != MAX_STREAMS) return fail(PipeError.BAD_PROTOCOL)
        val p4 = b[9].toInt() and 0xff
        if (p4 and PipeWire.P4_FLAG_MASK.inv() != 0) return fail(PipeError.BAD_PROTOCOL)
        val offer = get16(b, 10)
        if (offer < MIN_VALUE || offer > VALUE_CAP) return fail(PipeError.BAD_PROTOCOL)
        deviceNonce = b.copyOfRange(0, 8)
        val chosen = minOf(value, offer)
        if (chosen < MIN_VALUE) return fail(PipeError.BAD_PROTOCOL)
        val ack = ByteArray(20)
        System.arraycopy(b, 0, ack, 0, 8)
        val nonce = ByteArray(8)
        repeat(8) {
            if (!nonzero(nonce, 0, 8)) random(nonce)
        }
        if (!nonzero(nonce, 0, 8)) return fail(PipeError.NO_RESOURCES)
        System.arraycopy(nonce, 0, ack, 8, 8)
        ack[16] = MAX_STREAMS.toByte()
        val mine = flags() and PipeWire.PHONE_FLAG_MASK
        ack[17] = mine.toByte()
        put16(ack, 18, chosen)
        // HELLO_ACK and everything after it is framed at the chosen limit; it announces our flags,
        // so the first LINK_STATE follows only a later change (and goes at once).
        value = chosen
        peerFlags = p4
        sentFlags = mine
        announcedFlags = mine
        linkStateSent = false
        state = State.READY
        return queue(PipeOp.HELLO_ACK, 0, ack, ack.size)
    }

    private fun open(id: Int, b: ByteArray, n: Int, now: Long): Boolean {
        // IDs only increase; gaps are allowed and a skipped ID is retired (Q12).
        if (id <= highestId) return fail(PipeError.BAD_PROTOCOL) // duplicate or non-monotonic
        opens++
        val limit = get32(b, 0)
        val port = get16(b, 4)
        val type = b[6].toInt() and 0xff
        val length = b[7].toInt() and 0xff
        if (limit < 1 || limit > WINDOW || port == 0) return fail(PipeError.BAD_PROTOCOL)
        if (type == PipeWire.CONSOLE_TYPE) return openConsole(id, limit, port, length, now)
        val target = PipeTarget.fromWire(type, b, 8, length, port) ?: return fail(PipeError.BAD_PROTOCOL)
        highestId = id
        // Relay off (or no destination) before the slot check (erratum 6), then the rest of admit.
        val verdict = admit(target)
        if (verdict == PipeError.SERVICE_OFF) return refuse(id, PipeError.SERVICE_OFF, now)
        val slot = (0 until RELAY_SLOTS).map { streams[it] }.firstOrNull { !it.live } ?: return refuse(id, PipeError.BUSY, now)
        verdict?.let { return refuse(id, it, now) }
        slot.reset()
        slot.id = id
        slot.state = StreamState.CONNECTING
        slot.target = target
        slot.peerLimit = limit
        slot.openedAt = now
        return true
    }

    /** firmware-009 §6.2 #4: len ≠ 0 → BAD_PROTOCOL, port ≠ 1 → 17, not wanted → 16, a second console → 9. */
    private fun openConsole(id: Int, limit: Long, port: Int, length: Int, now: Long): Boolean {
        if (length != 0) return fail(PipeError.BAD_PROTOCOL)
        highestId = id
        if (port != PipeWire.CONSOLE_PORT) return refuse(id, PipeError.UNSUPPORTED, now)
        if (flags() and PipeWire.PHONE_CONSOLE_WANTED == 0) return refuse(id, PipeError.SERVICE_OFF, now)
        val slot = streams[CONSOLE_SLOT]
        if (slot.live) return refuse(id, PipeError.BUSY, now)
        if (!consoleOpened(id, PipeWire.CONSOLE_TYPE, port)) return refuse(id, PipeError.UNSUPPORTED, now)
        slot.reset()
        slot.id = id
        slot.state = StreamState.OPEN
        slot.peerLimit = limit
        slot.openedAt = now
        val ok = ByteArray(4)
        put32(ok, 0, PipeWire.CONSOLE_LIMIT)
        if (!queue(PipeOp.OPEN_OK, id, ok, 4)) return false
        slot.queuedLimit = PipeWire.CONSOLE_LIMIT
        slot.creditAt = now
        return true
    }

    /** OPEN_ERR for a stream never admitted; a refusal with 16 owes the P4 a LINK_STATE (§6.2 #3). */
    private fun refuse(id: Int, error: PipeError, now: Long): Boolean {
        streamEnd(StreamEnd(id, now, false, "open_err:${error.code}", false, 0, 0))
        if (error == PipeError.SERVICE_OFF) linkStateForced = true
        return openError(id, error, now)
    }

    private fun openError(id: Int, error: PipeError, openedAt: Long): Boolean {
        outcome(Outcome.OPEN_ERR, error, openedAt)
        val b = ByteArray(2)
        put16(b, 0, error.code)
        return queue(PipeOp.OPEN_ERR, id, b, 2)
    }

    // ---- Engine → session: TCP side (relay) -------------------------------------------------

    /** The stream's single TCP connect succeeded. false = the stream is gone: close the socket, send nothing. */
    fun connected(id: Int, now: Long): Boolean {
        val s = find(id) ?: return false
        if (state != State.READY || s.state != StreamState.CONNECTING) return false
        val b = ByteArray(4)
        put32(b, 0, PipeWire.INITIAL_LIMIT)
        if (!queue(PipeOp.OPEN_OK, id, b, 4)) return false
        s.state = StreamState.OPEN
        s.queuedLimit = PipeWire.INITIAL_LIMIT
        s.creditAt = now
        return true
    }

    /** The connect attempt failed (or was refused late); retires the ID with OPEN_ERR. */
    fun connectFailed(id: Int, error: PipeError) {
        val s = find(id) ?: return
        if (state != State.READY || s.state != StreamState.CONNECTING) return
        val openedAt = s.openedAt
        record(s, "open_err:${error.code}", byPeer = false)
        s.reset()
        if (error == PipeError.SERVICE_OFF) linkStateForced = true
        openError(id, error, openedAt)
    }

    /**
     * Local stream failure (TCP error, VPN loss, destination change, a malformed console record).
     * Until its OPEN_OK has started going out the device has seen no OPEN_OK, so it gets OPEN_ERR
     * (purging the OPEN_OK); after that, RESET. Nothing not yet started for the stream (OPEN_OK,
     * CREDIT, FIN) goes out first. A closing console is already ending: nothing more is sent.
     */
    fun resetStream(id: Int, error: PipeError) {
        val s = find(id) ?: return
        if (state != State.READY || s.state == StreamState.CLOSING) return
        if (s.state == StreamState.CONNECTING) return connectFailed(id, error)
        val okStarted = s.okSubmitted || controlStarted(PipeOp.OPEN_OK, id)
        val openedAt = s.openedAt
        record(s, if (okStarted) "reset:${error.code}" else "open_err:${error.code}", byPeer = false)
        end(s)
        if (!okStarted) {
            openError(id, error, openedAt)
            return
        }
        outcome(Outcome.LOCAL_RESET, error, openedAt)
        val b = ByteArray(2)
        put16(b, 0, error.code)
        queue(PipeOp.RESET, id, b, 2)
    }

    /** Free space for TCP reads on this relay stream; reads are never larger. */
    fun upSpace(id: Int): Int {
        val s = find(id) ?: return 0
        return if (state == State.READY && !s.console && s.state == StreamState.OPEN && !s.tcpEof) s.up.space else 0
    }

    fun tcpRead(id: Int, src: ByteArray, off: Int, n: Int): Int {
        if (upSpace(id) < n) return 0
        return find(id)!!.up.push(src, off, n)
    }

    fun tcpEof(id: Int) {
        val s = find(id) ?: return
        if (!s.console && s.state == StreamState.OPEN) s.tcpEof = true
    }

    /** Copies bytes for the socket writer without consuming them. */
    fun downPeek(id: Int, dst: ByteArray): Int {
        val s = find(id) ?: return 0
        if (state != State.READY || s.state != StreamState.OPEN) return 0
        return s.down.peek(dst, 0, dst.size)
    }

    /** A TCP write accepted [n] bytes: they are consumed (not proof of relay receipt). */
    fun downConsumed(id: Int, n: Int) {
        val s = find(id) ?: return
        if (state != State.READY || s.state != StreamState.OPEN || n > s.down.size) return
        s.down.drop(n)
        s.consumed += n
    }

    /** The device's FIN has drained to the socket: time for `shutdownOutput()`. */
    fun shutdownDue(id: Int): Boolean {
        val s = find(id) ?: return false
        return state == State.READY && s.state == StreamState.OPEN && s.peerFin && s.down.size == 0 && !s.outputShut
    }

    fun outputShutdown(id: Int) {
        find(id)?.outputShut = true
    }

    // ---- Engine → session: the console ------------------------------------------------------

    /**
     * One whole outbound console record (COMMAND or BINARY, already encoded) for the open console
     * [id]: OK when it fits the stream's ring (it is sent as the P4's credit allows), NO_CREDIT when
     * it does not fit now, CLOSED when the console is not open. Never partial.
     */
    fun consoleWrite(id: Int, b: ByteArray, off: Int, n: Int): SendResult {
        val s = find(id)
        if (state != State.READY || s == null || !s.console || s.state != StreamState.OPEN) return SendResult.CLOSED
        if (n > s.up.space) return SendResult.NO_CREDIT
        s.up.push(b, off, n)
        return SendResult.OK
    }

    /** Free bytes in the open console's outbound ring, 0 when it is not open. */
    fun consoleSpace(id: Int): Int {
        val s = find(id) ?: return 0
        return if (state == State.READY && s.console && s.state == StreamState.OPEN) s.up.space else 0
    }

    /**
     * The phone ends the open console [id] with CLOSE 0 (its records not yet sent are dropped);
     * the P4 may OPEN again per firmware-009 §5.3, and it is owed a LINK_STATE (§6.2 #3). The id is
     * retired by the P4's CLOSE_ACK (or its own CLOSE crossing ours). false = nothing to close.
     */
    fun closeConsole(id: Int): Boolean {
        val s = find(id) ?: return false
        if (state != State.READY || !s.console || s.state != StreamState.OPEN) return false
        // A CONSOLE_WANTED that already fell goes ahead of the CLOSE (firmware-010 §2, precision 1).
        if (!announceFlags()) return false
        val b = ByteArray(2)
        if (!queue(PipeOp.CLOSE, id, b, 2)) return false
        s.state = StreamState.CLOSING
        s.up.clear()
        purgeUnstarted(id, PipeOp.CREDIT)
        linkStateForced = true
        return true
    }

    // ---- Timers ----------------------------------------------------------------------------

    /**
     * Deadlines: the 3 s HELLO, reassembly, relay connects, the PONG, and the 150 s silence. The
     * timed send rules (CREDIT, FIN, PING, LINK_STATE) run at each send opportunity ([peek]).
     * false = the session failed.
     */
    fun tick(now: Long): Boolean {
        if (state == State.FAILED) return false
        lastNow = now
        if (state == State.AWAIT_HELLO && now - startedAt >= PipeWire.HELLO_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (assembling && now - assemblyAt >= PipeWire.REASSEMBLY_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (state != State.READY) return true
        for (s in streams) {
            if (s.state == StreamState.CONNECTING && now - s.openedAt >= PipeWire.CONNECT_DEADLINE_MS) connectFailed(s.id, PipeError.CONNECT_TIMEOUT)
        }
        if (state != State.READY) return false
        if (pingPending && now - pingAt >= PipeWire.PONG_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (now - lastRx >= PipeWire.SILENCE_MS) return fail(PipeError.DEADLINE)
        return true
    }

    /**
     * When the next timed send rule falls due (a CREDIT's 100 ms, the relay PING's 5 s, the
     * LINK_STATE spacing), on the session clock; [Long.MAX_VALUE] when none is pending. The engine
     * offers a send opportunity then, so a rule never waits for an unrelated event or the ticker.
     */
    fun nextDue(now: Long): Long {
        if (state != State.READY) return Long.MAX_VALUE
        var due = Long.MAX_VALUE
        for (s in streams) {
            if (s.state != StreamState.OPEN || s.peerFin) continue
            if (s.consumed + WINDOW > s.queuedLimit) due = minOf(due, s.creditAt + PipeWire.CREDIT_COALESCE_MS)
        }
        if (relayOpen() && !pingPending) due = minOf(due, lastRx + PipeWire.PING_IDLE_MS)
        val local = flags() and PipeWire.PHONE_FLAG_MASK
        if ((local != sentFlags || linkStateForced) && linkStateSent && unstarted(PipeOp.LINK_STATE, 0) == null) {
            due = minOf(due, linkStateAt + PipeWire.LINK_STATE_SPACING_MS)
        }
        return if (due == Long.MAX_VALUE) due else maxOf(due, now)
    }

    // ---- Phone → device: one submission at a time ------------------------------------------

    /**
     * A send opportunity: applies the timed rules at [now], then prepares the next TX value
     * (control first, then DATA within credit) and returns its size, 0 when idle. The same frame
     * is returned until [accept]: the engine submits it and calls [accept] only when the stack
     * definitely took it; any other outcome fails the session. The sequence number is consumed at
     * [accept], so nothing prepared-but-unsent leaves a gap.
     */
    fun peek(out: ByteArray, now: Long): Int {
        if (state != State.READY) return 0
        lastNow = now
        if (pending) {
            System.arraycopy(packet, 0, out, 0, packetSize)
            return packetSize
        }
        if (txSequence >= U32_MAX) {
            fail(PipeError.BAD_PROTOCOL)
            return 0
        }
        if (!opportunity(now)) return 0
        val room = value - HEADER
        var n: Int
        val op: PipeOp
        val id: Int
        var flags = 0
        if (count > 0) {
            val m = messages[front]
            op = m.op; id = m.id
            n = minOf(m.len - m.offset, room)
            flags = (if (m.offset == 0) FIRST else 0) or (if (m.offset + n == m.len) LAST else 0)
            System.arraycopy(m.body, m.offset, packet, HEADER, n)
            pendingControl = true
        } else {
            val s = nextData() ?: return 0
            n = minOf(room.toLong(), s.peerLimit - s.sent).toInt()
            n = s.up.peek(packet, HEADER, n)
            op = PipeOp.DATA; id = s.id
            pendingControl = false
        }
        packet[0] = VERSION.toByte()
        packet[1] = op.code.toByte()
        put16(packet, 2, id)
        put32(packet, 4, txSequence)
        put16(packet, 8, n)
        packet[10] = flags.toByte()
        packet[11] = 0
        packetSize = n + HEADER
        pending = true
        System.arraycopy(packet, 0, out, 0, packetSize)
        return packetSize
    }

    /** [peek] at the session's last known time (tests and callers without a clock of their own). */
    fun peek(out: ByteArray): Int = peek(out, lastNow)

    /** The stack accepted the frame from [peek]: consume its sequence and bytes. */
    fun accept(): Boolean {
        if (!pending) return false
        val n = packetSize - HEADER
        if (pendingControl) {
            val m = messages[front]
            m.offset += n
            if (m.offset == m.len) {
                if (m.op == PipeOp.HELLO_ACK) helloAckSent = true
                val s = find(m.id)
                if (s != null && s.state == StreamState.OPEN) {
                    if (m.op == PipeOp.OPEN_OK) {
                        s.receiveLimit = get32(m.body, 0)
                        s.okSubmitted = true
                    } else if (m.op == PipeOp.CREDIT) {
                        s.receiveLimit = get32(m.body, 0)
                    }
                }
                front = (front + 1) % CONTROL_QUEUE
                count--
            }
        } else {
            val s = find(get16(packet, 2))
            // A stream reset (or closed) while its DATA was being submitted keeps nothing to drop.
            if (s != null && s.state == StreamState.OPEN) {
                if (s.up.size < n) return fail(PipeError.BAD_PROTOCOL)
                s.up.drop(n)
                s.sent += n
                // The console's turn: one frame after three relay frames accepted while it waited.
                if (s.console) relayTurns = 0 else if (eligible(streams[CONSOLE_SLOT])) relayTurns++
            }
        }
        txSequence++
        pending = false
        packet.fill(0, 0, packetSize)
        return true
    }

    /**
     * Best-effort stream-0 RESET for a failed session; 0 when there is nothing safe to send. After
     * a version mismatch it is exactly [PipeWire.VERSION_SIGNAL], never under our own header byte.
     */
    fun failureFrame(out: ByteArray): Int {
        val why = error ?: return 0
        if (state != State.FAILED || failedByPeer || txSequence >= U32_MAX) return 0
        if (versionMismatch) {
            if (txSequence != 0L) return 0
            val signal = PipeWire.VERSION_SIGNAL
            System.arraycopy(signal, 0, out, 0, signal.size)
            return signal.size
        }
        out[0] = VERSION.toByte()
        out[1] = PipeOp.RESET.code.toByte()
        put16(out, 2, 0)
        put32(out, 4, txSequence)
        put16(out, 8, 2)
        out[10] = (FIRST or LAST).toByte()
        out[11] = 0
        put16(out, HEADER, why.code)
        return HEADER + 2
    }

    /** Ends everything: every stream, queue and reassembly. Idempotent; the first reason wins. */
    fun fail(why: PipeError): Boolean {
        if (state != State.FAILED) {
            state = State.FAILED
            error = why
        }
        for (s in streams) {
            if (s.live) record(s, "session_end", byPeer = failedByPeer)
            s.reset()
        }
        count = 0
        pending = false
        packet.fill(0)
        assembling = false
        assembly.fill(0)
        return false
    }

    private fun reject(why: PipeError): Rx {
        fail(why)
        return Rx.REJECTED
    }

    // ---- Send-opportunity rules ---------------------------------------------------------------

    /** The timed rules of one send opportunity, in the P4's order: LINK_STATE, per stream FIN and CREDIT, PING. */
    private fun opportunity(now: Long): Boolean {
        if (!linkState(now)) return false
        // In id order, as the fixture phone grants (the slots are by class, not by age).
        for (s in streams.filter { it.state == StreamState.OPEN }.sortedBy { it.id }) {
            // FIN only once every byte read from TCP has been submitted as DATA (after OPEN_OK).
            if (!s.console && s.okSubmitted && s.tcpEof && !s.finQueued && s.up.size == 0) {
                val b = ByteArray(4)
                put32(b, 0, s.sent)
                if (!queue(PipeOp.FIN, s.id, b, 4)) return false
                s.finQueued = true
            }
            if (s.peerFin) continue
            if (s.consumed > U32_MAX - WINDOW) return fail(PipeError.FLOW_VIOLATION)
            val limit = s.consumed + WINDOW
            if (limit > s.queuedLimit &&
                (limit - s.queuedLimit >= PipeWire.CREDIT_COALESCE_BYTES || now - s.creditAt >= PipeWire.CREDIT_COALESCE_MS)
            ) {
                val b = ByteArray(4)
                put32(b, 0, limit)
                if (!queue(PipeOp.CREDIT, s.id, b, 4)) return false
                s.queuedLimit = limit
                s.creditAt = now
            }
        }
        // The relay PING only: never a link PING of our own (the P4 sends that one).
        if (relayOpen() && !pingPending && now - lastRx >= PipeWire.PING_IDLE_MS) {
            val b = ByteArray(4)
            random(b)
            pingCookie = get32(b, 0)
            pingAt = now
            pingPending = true
            if (!queue(PipeOp.PING, 0, b, 4)) return false
        }
        return true
    }

    /**
     * The phone's current flags as LINK_STATE now, ahead of the frames queued next, whatever the 1 s
     * spacing (the P4 enforces no receive rate). firmware-010 §2 asks for it before or with what
     * follows: RELAY_ON 0 before the relay RESETs, CONSOLE_WANTED 0 before a console CLOSE 0 (else
     * the P4 reopens after 2, 5 and 10 s). An unsent LINK_STATE is updated in place, which keeps it
     * ahead too. Nothing when these flags were already announced. false = the control queue is full.
     */
    fun announceFlags(now: Long = lastNow): Boolean {
        if (state != State.READY) return true
        val local = flags() and PipeWire.PHONE_FLAG_MASK
        if (local == sentFlags) return true
        val b = ByteArray(4)
        put32(b, 0, local.toLong())
        unstarted(PipeOp.LINK_STATE, 0)?.let {
            System.arraycopy(b, 0, it.body, 0, 4)
            sentFlags = local
            announcedFlags = local
            return true
        }
        if (!queue(PipeOp.LINK_STATE, 0, b, 4)) return false
        sentFlags = local
        announcedFlags = local
        linkStateAt = now
        linkStateSent = true
        return true
    }

    /** LINK_STATE as the P4 sends its own: a full snapshot on change, spaced 1 s from queue time. */
    private fun linkState(now: Long): Boolean {
        val local = flags() and PipeWire.PHONE_FLAG_MASK
        if (local == sentFlags && !linkStateForced) return true
        val b = ByteArray(4)
        put32(b, 0, local.toLong())
        unstarted(PipeOp.LINK_STATE, 0)?.let {
            System.arraycopy(b, 0, it.body, 0, 4)
            sentFlags = local
            announcedFlags = local
            linkStateForced = false
            return true
        }
        // The first one after READY goes at once (HELLO_ACK was the announcement).
        if (linkStateSent && now - linkStateAt < PipeWire.LINK_STATE_SPACING_MS) return true
        if (!queue(PipeOp.LINK_STATE, 0, b, 4)) return false
        sentFlags = local
        announcedFlags = local
        linkStateAt = now
        linkStateSent = true
        linkStateForced = false
        return true
    }

    private fun relayOpen(): Boolean = (0 until RELAY_SLOTS).any { streams[it].state == StreamState.OPEN }

    private fun eligible(c: Stream): Boolean = c.state == StreamState.OPEN && c.okSubmitted && c.up.size > 0 && c.peerLimit > c.sent

    /** Relays round-robin over their slots; the console when no relay can send, or after three relay frames. */
    private fun nextData(): Stream? {
        var pick: Stream? = null
        for (i in 0 until RELAY_SLOTS) {
            val c = streams[(round + i) % RELAY_SLOTS]
            if (eligible(c)) {
                pick = c
                break
            }
        }
        val console = streams[CONSOLE_SLOT]
        if (eligible(console) && (pick == null || relayTurns >= 3)) return console
        if (pick == null) return null
        round = (streams.indexOf(pick) + 1) % RELAY_SLOTS
        return pick
    }

    private fun retired(id: Int): Boolean = id in 1..highestId && find(id) == null

    private fun record(s: Stream, how: String, byPeer: Boolean, closeReason: Int? = null) =
        streamEnd(StreamEnd(s.id, s.openedAt, s.okSubmitted, how, byPeer, s.sent, s.received, s.console, closeReason))

    /** A control message of [op] for [id] has started going out (partly submitted or pending). */
    private fun controlStarted(op: PipeOp, id: Int): Boolean {
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.op == op && m.id == id && started(i)) return true
        }
        return false
    }

    /** Not yet started: no fragment accepted and not the frame pending submission. */
    private fun started(i: Int): Boolean = messages[(front + i) % CONTROL_QUEUE].offset > 0 || (i == 0 && pending && pendingControl)

    private fun unstarted(op: PipeOp, id: Int): Message? {
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.op == op && m.id == id && !started(i)) return m
        }
        return null
    }

    /**
     * [s] ends (the device's CLOSE/RESET/CLOSE_ACK, or a local reset): drop it and every
     * not-yet-started message for it, so no OPEN_OK, CREDIT, FIN or CLOSE follows. A message
     * already being submitted stays.
     */
    private fun end(s: Stream) {
        val id = s.id
        s.reset()
        purgeUnstarted(id, null)
    }

    /** Drops the unstarted messages for [id] ([op] only, or every opcode when null), keeping the order of the rest. */
    private fun purgeUnstarted(id: Int, op: PipeOp?) {
        var kept = 0
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.id == id && (op == null || m.op == op) && !started(i)) continue
            if (kept != i) {
                val dst = messages[(front + kept) % CONTROL_QUEUE]
                dst.op = m.op; dst.id = m.id; dst.len = m.len; dst.offset = m.offset
                System.arraycopy(m.body, 0, dst.body, 0, m.len)
            }
            kept++
        }
        count = kept
    }

    private fun queue(op: PipeOp, id: Int, b: ByteArray, n: Int): Boolean {
        if (n > CONTROL_CAP) return fail(PipeError.BAD_PROTOCOL)
        // CREDIT, LINK_STATE and PONG (newest cookie) are snapshots: an unstarted one is
        // overwritten in place and keeps its position.
        if (op == PipeOp.CREDIT || (id == 0 && (op == PipeOp.LINK_STATE || op == PipeOp.PONG))) {
            unstarted(op, id)?.let {
                System.arraycopy(b, 0, it.body, 0, n)
                return true
            }
        }
        if (count == CONTROL_QUEUE) return fail(PipeError.NO_RESOURCES)
        val m = messages[(front + count) % CONTROL_QUEUE]
        m.op = op; m.id = id; m.len = n; m.offset = 0
        if (n > 0) System.arraycopy(b, 0, m.body, 0, n)
        count++
        return true
    }

    private fun nonzero(b: ByteArray, off: Int, n: Int): Boolean {
        for (i in off until off + n) if (b[i].toInt() != 0) return true
        return false
    }
}
