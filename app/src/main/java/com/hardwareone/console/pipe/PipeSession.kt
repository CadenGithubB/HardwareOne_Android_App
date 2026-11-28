package com.hardwareone.console.pipe

import com.hardwareone.console.pipe.PipeWire.CONSOLE_SLOT
import com.hardwareone.console.pipe.PipeWire.CONTROL_CAP
import com.hardwareone.console.pipe.PipeWire.CONTROL_QUEUE
import com.hardwareone.console.pipe.PipeWire.FIRST
import com.hardwareone.console.pipe.PipeWire.FLAG_MUST_UNDERSTAND
import com.hardwareone.console.pipe.PipeWire.FRAME_MUST_UNDERSTAND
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
 * The phone's half of the inner protocol (the firmware's phone link v2, wire version 1): a pure,
 * bounded protocol and stream-state owner for ONE authenticated session. No Bluetooth, crypto,
 * sockets, threads or clocks: the engine decrypts each secure DATA value into one inner frame,
 * calls every method under a single lock and passes `now` in milliseconds. The session is created
 * when CONFIRM_ACK verifies, so its HELLO deadline starts there, and a fresh connection gets a
 * fresh instance: nothing (sequence numbers, stream IDs, buffers) survives a reconnect.
 *
 * It is the phone-side counterpart of the firmware's `BLE_PhonePipeCore.h` and follows the
 * firmware's reference phone (`tools/phone_link_peer/hw1peer/inner.py`) rule for rule, so the X1
 * sessions replay byte for byte:
 *
 *  - HELLO (at least 16 bytes) carries `max_streams 3`, the P4's flags (CONSOLE_OFFERED) and its
 *    capability word; HELLO_ACK (24 bytes) answers with 3, the phone's flags (RELAY_ON,
 *    CONSOLE_WANTED) and [localCaps]. Both sides use only the common bits ([caps]): without the
 *    relay bit no relay OPEN is admitted, without the console bit no console. A HELLO under
 *    another inner version byte is answered with the version signal ([PipeWire.versionReset]) as
 *    the first frame, then the end; a shorter HELLO under this one is BAD_PROTOCOL.
 *  - Sizes are minimums (bytes after the known fields are ignored); unknown flag, header and
 *    capability bits are ignored, except the must-understand bits (header flags 0xF0, flag bytes
 *    0xC0), which fail the session with MUST_UNDERSTAND (19). After READY a whole control message
 *    with an unknown op is answered UNSUPPORTED (stream 0, `op | 0 | stream`) and skipped; the
 *    P4's UNSUPPORTED is counted and never answered. A nonzero error code this app does not know
 *    (stream or session RESET) is a failure without a name ([PipeError.OTHER], raw [errorCode]);
 *    an unknown CLOSE reason closes the stream with an error.
 *  - Slots 0 and 1 carry relay streams, slot 2 the console (OPEN address type 4, port 1). A relay
 *    OPEN while RELAY_ON is clear, and a console OPEN while CONSOLE_WANTED is clear, get OPEN_ERR 16
 *    followed by a LINK_STATE with the current flags; a console on another port 17; a second
 *    console or a third relay 9.
 *  - LINK_STATE (stream 0, a 4-byte flag snapshot) both ways; ours on change, at most once a
 *    second, an unsent one overwritten in place.
 *  - Credit is `consumed + 4096`, decided at each send opportunity once that is at least 512 B
 *    past the last grant or 100 ms after it. Relay OPEN_OK grants 1024; console OPEN_OK 4096.
 *  - The phone CLOSEs only the console ([consoleClose], reasons 0..5) and fails the session if no
 *    CLOSE_ACK comes within 2 s. Its own relay failures are RESET (terminal, no ACK), TCP EOF is
 *    FIN; FIN on the console is a protocol error.
 *  - [endSession] queues a stream-0 RESET (18 PAUSED: the ordinary end) behind what is queued.
 *  - No P4 frame for [PipeWire.SILENCE_MS] fails the session (the P4 PINGs after 60 s idle).
 *
 * Storage is fixed at construction: three stream slots with one 4 KiB ring per direction, thirteen
 * control-message descriptors and one 272-byte reassembly buffer. Peer-supplied lengths never
 * size an allocation. The phone never opens streams, retransmits, or revives a retired stream ID.
 */
class PipeSession(
    /** Largest inner frame the secure channel carries, P = V - 25; HELLO_ACK may choose less. */
    maxFrame: Int,
    now: Long,
    /** Decides a relay OPEN before any DNS/TCP (allowlist first, then VPN). null = go ahead and connect. */
    private val admit: (PipeTarget) -> PipeError?,
    /** Fills the array from a cryptographic RNG (phone nonce, PING cookies). */
    private val random: (ByteArray) -> Unit,
    /** Per-stream outcomes for diagnostics (F3): what ended, how, and when its OPEN arrived. */
    private val outcome: (Outcome, PipeError?, Long) -> Unit = { _, _, _ -> },
    /** Every stream leaving the session, for the qualification log (row 10). */
    private val streamEnd: (StreamEnd) -> Unit = {},
    /** Where the console stream goes; null = this session never wants a console. */
    private val console: ConsoleSink? = null,
    /** RELAY_ON: the user's relay switch (with a destination saved). Changeable at any time. */
    relayOn: Boolean = true,
    /** CONSOLE_WANTED (only with a [console]). Changeable at any time. */
    consoleWanted: Boolean = false,
) {
    /** A stream outcome: the phone's OPEN_ERR, RESET or console CLOSE, or the device's RESET or CLOSE. */
    enum class Outcome { OPEN_ERR, LOCAL_RESET, PEER_RESET, PEER_CLOSE, LOCAL_CLOSE }

    /** How a stream left the session; [ConsoleSink.onConsoleEnd] carries it with a code. */
    enum class EndHow {
        /** The P4's CLOSE; code = its reason (answered with CLOSE_ACK). */
        PEER_CLOSE,
        /** The P4's stream RESET; code = its error. */
        PEER_RESET,
        /** Our console CLOSE, acknowledged; code = our reason. */
        LOCAL_CLOSE,
        /** Our stream RESET; code = our error. */
        LOCAL_RESET,
        /** Our OPEN_ERR for a stream that never opened; code = our error. */
        REFUSED,
        /** The session ended under it; code = the session error (0: none). */
        SESSION,
    }

    /**
     * The console stream's consumer. Calls arrive inline from [receive] (under the engine lock) and
     * must not block or call back into the engine; the P4 paces the console by withholding CREDIT.
     */
    interface ConsoleSink {
        /** A console stream was admitted (OPEN_OK 4096 queued): its record stream starts fresh. */
        fun onConsoleOpen(id: Int)

        /**
         * P4 record bytes, in order, any split; they count as consumed at once. false = they hold a
         * malformed record: the session answers with stream RESET 1. The array is reused: copy.
         */
        fun onConsoleBytes(data: ByteArray, off: Int, len: Int): Boolean

        /** The console stream is gone. */
        fun onConsoleEnd(id: Int, how: EndHow, code: Int)
    }

    /**
     * A stream that is gone. [how] is `close:<reason>` (either side; [byPeer]), `reset:<code>`
     * (either side), `open_err:<code>` or `session_end`. Byte counts are DATA body bytes; no target
     * or content.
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
    )

    /** FAILED is every end: [endKind] says which, [error] the code. */
    enum class State { AWAIT_HELLO, READY, ENDING, FAILED }

    /** Why the session is over. */
    enum class EndKind {
        /** We refused something from the P4, or a local limit or deadline: [failureFrame] says it. */
        FAILED,
        /** The P4 sent a stream-0 RESET. */
        PEER_RESET,
        /** Our stream-0 RESET ([endSession]) was accepted by the stack. */
        LOCAL_RESET,
        /** Our version signal was accepted by the stack. */
        VERSION,
    }

    enum class StreamState { FREE, CONNECTING, OPEN, CLOSING }
    enum class Rx { ACCEPTED, BAD_LENGTH, REJECTED }

    class Stream internal constructor(
        /** Slot 2: the console. Fixed per slot. */
        val console: Boolean,
    ) {
        var id = 0
            internal set
        var state = StreamState.FREE
            internal set
        var target: PipeTarget? = null
            internal set
        /** TCP (or console) → device bytes waiting to be sent as DATA. */
        internal val up = ByteRing(WINDOW)
        /** Device → TCP bytes waiting for the socket writer (relay only). */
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
        /** Our latest grant, queued or sent (OPEN_OK, then CREDIT), and when it was decided. */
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
        /** Our console CLOSE: its reason, and when the stack took it (-1: not yet). */
        internal var closeReason = 0
        internal var closeSentAt = -1L
        val live: Boolean get() = state != StreamState.FREE
        val upBuffered: Int get() = up.size
        val downBuffered: Int get() = down.size

        internal fun reset() {
            id = 0; state = StreamState.FREE; target = null
            up.clear(); down.clear()
            sent = 0; peerLimit = 0; received = 0; consumed = 0; receiveLimit = 0
            queuedLimit = 0; creditAt = 0; openedAt = 0
            okSubmitted = false; peerFin = false; tcpEof = false; finQueued = false; outputShut = false
            closeReason = 0; closeSentAt = -1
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
    /** The end's code as on the wire ([error]'s, or the raw number behind [PipeError.OTHER]); 0 = none. */
    var errorCode: Int = 0
        private set
    var endKind: EndKind? = null
        private set
    /** True when the device ended the session with RESET on stream 0 (nothing to send back). */
    val failedByPeer: Boolean get() = endKind == EndKind.PEER_RESET
    /** Current max inner frame: the local limit until HELLO_ACK, then the negotiated one. */
    var value: Int = maxFrame
        private set
    /** HELLO_ACK has been accepted by the stack (the phone's local readiness, nothing more). */
    var helloAckSent = false
        private set
    /** OPENs the device sent in this session, admitted or refused (evidence of its progress). */
    var opens = 0
        private set
    /** The device's pipe HELLO nonce, as on the wire: the session's `corr` in both sides' logs. */
    var deviceNonce: ByteArray? = null
        private set
    var txSequence = 0L
        private set
    var rxSequence = 0L
        private set
    /** Slots 0..1 relay, slot 2 the console. */
    val streams = arrayOf(Stream(false), Stream(false), Stream(true))

    var relayOn: Boolean = relayOn
        private set
    var consoleWanted: Boolean = consoleWanted
        private set
    private var p4Flags = 0
    private var p4Caps = 0L
    private var sentFlags = 0
    private var linkSent = false
    private var linkAt = 0L
    private var linkForced = false

    private var highestId = 0
    /** The stream that sent DATA last: the next DATA goes to the next ID after it that can send. */
    private var lastDataId = 0
    private val startedAt = now
    private var lastRx = now
    private var pingPending = false
    private var pingAt = 0L
    private var pingCookie = 0L

    private val messages = Array(CONTROL_QUEUE) { Message() }
    private var front = 0
    private var count = 0

    private val packet = ByteArray(VALUE_CAP)
    private var packetSize = 0
    private var pending = false
    private var pendingControl = false
    /** The version signal is due (sent instead of anything queued) / is the pending frame. */
    private var versionDue = false
    private var pendingVersion = false

    private val assembly = ByteArray(CONTROL_CAP)
    private var assembling = false
    /** The op byte of the message being reassembled (an unknown one is reassembled too). */
    private var assemblyOp = 0
    private var assemblyId = 0
    private var assemblySize = 0
    private var assemblyAt = 0L

    init {
        if (value < MIN_VALUE || value > VALUE_CAP) fail(PipeError.BAD_PROTOCOL)
    }

    val liveStreams: Int get() = streams.count { it.live }
    /** Live relay streams (slots 0 and 1). */
    val liveRelays: Int get() = (0 until RELAY_SLOTS).count { streams[it].live }
    val queuedControl: Int get() = count
    val pingOutstanding: Boolean get() = pingPending

    /**
     * Nothing here waits on a short timer, so the engine may tick slowly: READY, no reassembly,
     * ping, prepared or queued frame, or LINK_STATE still to send, no relay stream (CONNECTING,
     * FIN, CLOSE_ACK and PING timing), and a console that is open with no data held and no
     * CREDIT owed. Only [SILENCE_MS][PipeWire.SILENCE_MS] is left to check.
     */
    val idle: Boolean get() {
        if (state != State.READY || assembling || pingPending || pending || count > 0 || versionDue) return false
        if (linkForced || localFlags != sentFlags) return false
        for (i in 0 until RELAY_SLOTS) if (streams[i].live) return false
        val c = streams[CONSOLE_SLOT]
        if (c.live) {
            if (c.state != StreamState.OPEN || c.up.size > 0 || c.down.size > 0) return false
            if (!c.peerFin && c.consumed + WINDOW > c.queuedLimit) return false
        }
        return true
    }
    /** P4 ops this session did not know, answered with UNSUPPORTED (an overwritten answer still counts). */
    var unknownSkipped = 0
        private set
    /** The P4's UNSUPPORTED answers (it did not know one of our ops), and the last op it named. */
    var peerUnsupported = 0
        private set
    var lastPeerUnsupported = 0
        private set

    /** Our flag byte as HELLO_ACK and LINK_STATE carry it. */
    val localFlags: Int
        get() = (if (relayOn) PipeWire.PHONE_RELAY_ON else 0) or
            (if (consoleWanted && console != null) PipeWire.PHONE_CONSOLE_WANTED else 0)

    /**
     * The capability word our HELLO_ACK announces: relay always (the session admits relay OPENs),
     * console with a [console] sink. Only bits this app implements.
     */
    val localCaps: Long get() = PipeWire.CAP_RELAY or (if (console != null) PipeWire.CAP_CONSOLE else 0L)
    /** The P4's capability word from its HELLO, unknown bits included (0 unless READY). */
    val deviceCaps: Long get() = if (state == State.READY) p4Caps else 0L
    /** The features both sides announced (0 unless READY). */
    val caps: Long get() = if (state == State.READY) localCaps and p4Caps else 0L

    /**
     * The P4's known flags from HELLO and its latest LINK_STATE (0 unless READY); CONSOLE_OFFERED
     * reads 0 without the common console bit.
     */
    val deviceFlags: Int
        get() = if (state != State.READY) 0
        else if (caps and PipeWire.CAP_CONSOLE == 0L) p4Flags and PipeWire.P4_CONSOLE_OFFERED.inv() else p4Flags
    val consoleOffered: Boolean get() = deviceFlags and PipeWire.P4_CONSOLE_OFFERED != 0

    /** The console stream's ID, 0 when none is live. */
    val consoleId: Int get() = streams[CONSOLE_SLOT].let { if (it.live) it.id else 0 }
    /** The console stream is open for records (OPEN_OK queued or sent, no CLOSE of ours). */
    val consoleOpen: Boolean get() = streams[CONSOLE_SLOT].state == StreamState.OPEN

    fun find(id: Int): Stream? = if (id == 0) null else streams.firstOrNull { it.id == id && it.live }

    private fun relay(id: Int): Stream? = find(id)?.takeIf { !it.console }

    // ---- Local controls --------------------------------------------------------------------

    /** RELAY_ON. A change after READY goes out as LINK_STATE; while it is off every relay OPEN gets 16. */
    fun setRelayOn(on: Boolean) {
        relayOn = on
    }

    /**
     * CONSOLE_WANTED. While it is clear a console OPEN gets 16; clearing it while the console is open
     * asks the P4 to close it (it answers with CLOSE 4).
     */
    fun setConsoleWanted(wanted: Boolean) {
        consoleWanted = wanted
    }

    /** Queues a PING now (one outstanding at a time); its PONG is due within 5 s. */
    fun ping(now: Long): Boolean {
        if (state != State.READY || pingPending) return false
        return queuePing(now)
    }

    /**
     * Ends the session with a stream-0 RESET ([code], 18 PAUSED by default) queued behind what is
     * already queued; once the stack took it the session is over ([EndKind.LOCAL_RESET]).
     */
    fun endSession(code: PipeError = PipeError.PAUSED): Boolean {
        require(code != PipeError.OTHER) { "OTHER is not a wire code" }
        if (state != State.READY) return false
        val b = ByteArray(2)
        put16(b, 0, code.code)
        if (!queue(PipeOp.RESET, 0, b, 2)) return false
        state = State.ENDING
        return true
    }

    // ---- Device → phone -------------------------------------------------------------------

    /**
     * Validates and takes one RX value. ACCEPTED means the frame is copied into owned state and
     * the write may be acknowledged. Anything else has already failed the whole session.
     */
    fun receive(frame: ByteArray, size: Int, now: Long): Rx {
        if (state == State.FAILED) return Rx.REJECTED
        // Our stream-0 RESET or version signal is on its way: nothing from the P4 matters now.
        if (state == State.ENDING) return Rx.ACCEPTED
        if (size < HEADER || size > frame.size || size > value || get16(frame, 8) != size - HEADER) {
            fail(PipeError.BAD_PROTOCOL)
            return Rx.BAD_LENGTH
        }
        // A P4 speaking another inner version: the version signal is our first and only frame.
        if (state == State.AWAIT_HELLO && frame[0].toInt() != VERSION) {
            versionSignal()
            return Rx.ACCEPTED
        }
        if (frame[0].toInt() != VERSION || get32(frame, 4) != rxSequence || rxSequence == U32_MAX) return reject(PipeError.BAD_PROTOCOL)
        rxSequence++
        lastRx = now
        // Header byte 11 and the reserved flag bits 2-3 are ignored; a must-understand bit is a newer peer.
        if (frame[10].toInt() and FRAME_MUST_UNDERSTAND != 0) return reject(PipeError.MUST_UNDERSTAND)
        val op = frame[1].toInt() and 0xff
        val id = get16(frame, 2)
        val n = size - HEADER
        val flags = frame[10].toInt() and (FIRST or LAST)

        if (op == PipeOp.DATA.code) {
            if (flags != 0 || assembling || n == 0 || id == 0 || state != State.READY) return reject(PipeError.BAD_PROTOCOL)
            val s = find(id) ?: return if (retired(id)) Rx.ACCEPTED else reject(PipeError.BAD_PROTOCOL)
            // Crossed our console CLOSE: discarded.
            if (s.state == StreamState.CLOSING) return Rx.ACCEPTED
            if (s.state != StreamState.OPEN || !s.okSubmitted || s.peerFin) return reject(PipeError.BAD_PROTOCOL)
            if (s.received + n > s.receiveLimit || (!s.console && n > s.down.space)) return reject(PipeError.FLOW_VIOLATION)
            s.received += n
            if (s.console) {
                // Handed on at once (the sink never blocks), so it counts as consumed.
                s.consumed += n
                val ok = console?.onConsoleBytes(frame, HEADER, n) ?: true
                if (!ok && s.state == StreamState.OPEN && streams[CONSOLE_SLOT] === s) localEnd(s, PipeError.BAD_PROTOCOL)
                return if (state == State.FAILED) Rx.REJECTED else Rx.ACCEPTED
            }
            s.down.push(frame, HEADER, n)
            return Rx.ACCEPTED
        }

        // Control: FIRST [continuation…] LAST, contiguous, one buffer, same opcode and stream. An
        // unknown op is reassembled like any other (future ops are control messages of <= 272 B).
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
        val ok = control(op, id, assembly, assemblySize, now)
        assembly.fill(0, 0, assemblySize)
        return if (ok && state != State.FAILED) Rx.ACCEPTED else Rx.REJECTED
    }

    private fun control(code: Int, id: Int, b: ByteArray, n: Int, now: Long): Boolean {
        if (id == 0) return linkControl(code, b, n)
        if (state != State.READY) return fail(PipeError.BAD_PROTOCOL)
        val op = PipeOp.of(code) ?: return unsupported(code, id)
        // Sizes are minimums: bytes after the known fields are ignored (OPEN's host runs to its
        // length byte, so an OPEN can only grow after the host). A RESET's code must be nonzero.
        val valid = when (op) {
            PipeOp.OPEN -> n >= 8 && n >= 8 + (b[7].toInt() and 0xff)
            PipeOp.CREDIT, PipeOp.FIN -> n >= 4
            PipeOp.CLOSE -> n >= 2
            PipeOp.CLOSE_ACK -> true
            PipeOp.RESET -> n >= 2 && get16(b, 0) != 0
            else -> false
        }
        if (!valid) return fail(PipeError.BAD_PROTOCOL)
        if (op == PipeOp.OPEN) return open(id, b, n, now)

        val s = find(id)
        if (s == null) {
            // Refused, reset, ended or retired: a CLOSE (any reason) gets CLOSE_ACK, other late
            // frames are discarded. An ID never opened is an error.
            if (id > highestId) return fail(PipeError.BAD_PROTOCOL)
            if (op == PipeOp.CLOSE) return queue(PipeOp.CLOSE_ACK, id, b, 0)
            return true
        }
        when (op) {
            PipeOp.CLOSE -> {
                // Known reasons by class: a relay 0..1, the console 0..5. Another one is accepted and
                // closes the stream with an error (the number is kept in the record and the sink's code).
                val reason = get16(b, 0)
                outcome(Outcome.PEER_CLOSE, null, s.openedAt)
                record(s, "close:$reason", byPeer = true)
                endStream(s, EndHow.PEER_CLOSE, reason)
                return queue(PipeOp.CLOSE_ACK, id, b, 0)
            }
            PipeOp.RESET -> {
                // A nonzero code this app does not know is a failure without a name (null here).
                val code = get16(b, 0)
                outcome(Outcome.PEER_RESET, PipeError.of(code), s.openedAt)
                record(s, "reset:$code", byPeer = true)
                endStream(s, EndHow.PEER_RESET, code)
                return true
            }
            PipeOp.CLOSE_ACK -> {
                // Only for our own console CLOSE, once the stack took it.
                if (s.state != StreamState.CLOSING || s.closeSentAt < 0) return fail(PipeError.BAD_PROTOCOL)
                outcome(Outcome.LOCAL_CLOSE, null, s.openedAt)
                record(s, "close:${s.closeReason}", byPeer = false)
                endStream(s, EndHow.LOCAL_CLOSE, s.closeReason)
                return true
            }
            else -> {}
        }
        // The console has no TCP end to report.
        if (op == PipeOp.FIN && s.console) return fail(PipeError.BAD_PROTOCOL)
        // CREDIT or FIN that crossed our CLOSE.
        if (s.state == StreamState.CLOSING) return true
        if (s.state != StreamState.OPEN || !s.okSubmitted) return fail(PipeError.BAD_PROTOCOL)
        return when (op) {
            PipeOp.CREDIT -> {
                val limit = get32(b, 0)
                if (limit < s.peerLimit || limit > s.sent + WINDOW) return fail(PipeError.FLOW_VIOLATION)
                s.peerLimit = limit
                true
            }
            else -> { // FIN on a relay stream: once, at exactly the bytes we received.
                if (s.peerFin || get32(b, 0) != s.received) return fail(PipeError.BAD_PROTOCOL)
                s.peerFin = true
                true
            }
        }
    }

    private fun linkControl(op: Int, b: ByteArray, n: Int): Boolean {
        // The P4's end, in any state: a code this app does not know is still a failure (OTHER).
        if (op == PipeOp.RESET.code && n >= 2 && get16(b, 0) != 0) {
            endKind = EndKind.PEER_RESET
            errorCode = get16(b, 0)
            return fail(PipeError.received(errorCode))
        }
        if (state == State.AWAIT_HELLO) return if (op == PipeOp.HELLO.code) hello(b, n) else fail(PipeError.BAD_PROTOCOL)
        when {
            // PONG echoes the first 4 bytes.
            op == PipeOp.PING.code && n >= 4 -> return queue(PipeOp.PONG, 0, b, 4)
            op == PipeOp.PONG.code && n >= 4 && pingPending && get32(b, 0) == pingCookie -> {
                pingPending = false
                return true
            }
            // A full snapshot of the P4's flags (byte 0; bytes 1-3 ignored); it asks for no answer.
            op == PipeOp.LINK_STATE.code && n >= 4 -> {
                if (b[0].toInt() and FLAG_MUST_UNDERSTAND != 0) return fail(PipeError.MUST_UNDERSTAND)
                p4Flags = b[0].toInt() and PipeWire.P4_FLAG_MASK
                return true
            }
            // The P4 did not know one of our ops: counted, the session goes on, never answered.
            op == PipeOp.UNSUPPORTED.code && n >= PipeWire.UNSUPPORTED_SIZE -> {
                peerUnsupported++
                lastPeerUnsupported = b[0].toInt() and 0xff
                return true
            }
            PipeOp.of(op) == null -> return unsupported(op, 0)
        }
        return fail(PipeError.BAD_PROTOCOL)
    }

    /** An op this session does not know, once READY: UNSUPPORTED {op, 0, stream} on stream 0, then skipped. */
    private fun unsupported(op: Int, id: Int): Boolean {
        unknownSkipped++
        val b = ByteArray(PipeWire.UNSUPPORTED_SIZE)
        b[0] = op.toByte()
        put16(b, 2, id)
        return queue(PipeOp.UNSUPPORTED, 0, b, b.size)
    }

    private fun hello(b: ByteArray, n: Int): Boolean {
        // HELLO: nonce 0 | max streams 8 | flags 9 | value u16 10 | caps u32 12, at least 16 bytes.
        // The firmware's reference phone (hw1peer inner.py) refuses any other stream count and a
        // pre-1.0 P4's 12-byte HELLO as BAD_PROTOCOL: only another version byte gets the version signal.
        if (n < PipeWire.HELLO_SIZE || !nonzero(b, 0, 8) || (b[8].toInt() and 0xff) != MAX_STREAMS) return fail(PipeError.BAD_PROTOCOL)
        if (b[9].toInt() and FLAG_MUST_UNDERSTAND != 0) return fail(PipeError.MUST_UNDERSTAND)
        val offer = get16(b, 10)
        if (offer < MIN_VALUE || offer > VALUE_CAP) return fail(PipeError.BAD_PROTOCOL)
        deviceNonce = b.copyOfRange(0, 8)
        p4Flags = b[9].toInt() and PipeWire.P4_FLAG_MASK
        p4Caps = get32(b, 12)
        val chosen = minOf(value, offer)
        if (chosen < MIN_VALUE) return fail(PipeError.BAD_PROTOCOL)
        // HELLO_ACK: nonce echo 0 | phone nonce 8 | max streams 16 | flags 17 | value u16 18 | caps u32 20.
        val ack = ByteArray(PipeWire.HELLO_ACK_SIZE)
        System.arraycopy(b, 0, ack, 0, 8)
        val nonce = ByteArray(8)
        repeat(8) {
            if (!nonzero(nonce, 0, 8)) random(nonce)
        }
        if (!nonzero(nonce, 0, 8)) return fail(PipeError.NO_RESOURCES)
        System.arraycopy(nonce, 0, ack, 8, 8)
        val flags = localFlags
        ack[16] = MAX_STREAMS.toByte()
        ack[17] = flags.toByte()
        put16(ack, 18, chosen)
        put32(ack, 20, localCaps)
        // HELLO_ACK and everything after it is framed at the chosen limit.
        value = chosen
        state = State.READY
        // HELLO_ACK announces the flags; the first change after it goes out at once.
        sentFlags = flags
        return queue(PipeOp.HELLO_ACK, 0, ack, ack.size)
    }

    private fun open(id: Int, b: ByteArray, n: Int, now: Long): Boolean {
        // IDs only increase (one space for relay and console); a skipped ID is retired (Q12).
        if (id <= highestId) return fail(PipeError.BAD_PROTOCOL)
        val limit = get32(b, 0)
        val port = get16(b, 4)
        val type = b[6].toInt() and 0xff
        val length = b[7].toInt() and 0xff
        if (limit < 1 || limit > WINDOW || port == 0) return fail(PipeError.BAD_PROTOCOL)
        if (type == PipeTarget.LOCAL) {
            if (length != 0) return fail(PipeError.BAD_PROTOCOL)
            admitted(id)
            // Without the common console bit the P4 reads CONSOLE_WANTED as 0 and opens no console;
            // one that does anyway is refused like an unwanted one.
            val refusal = when {
                port != PipeWire.CONSOLE_PORT -> PipeError.UNSUPPORTED
                localFlags and PipeWire.PHONE_CONSOLE_WANTED == 0 || caps and PipeWire.CAP_CONSOLE == 0L -> PipeError.SERVICE_OFF
                streams[CONSOLE_SLOT].live -> PipeError.BUSY
                else -> null
            }
            if (refusal != null) return refuse(id, refusal, now, console = true)
            val ok = ByteArray(4)
            put32(ok, 0, PipeWire.CONSOLE_LIMIT)
            if (!queue(PipeOp.OPEN_OK, id, ok, 4)) return false
            val s = streams[CONSOLE_SLOT]
            s.reset()
            s.id = id
            s.state = StreamState.OPEN
            s.peerLimit = limit
            s.queuedLimit = PipeWire.CONSOLE_LIMIT
            s.creditAt = now
            s.openedAt = now
            console?.onConsoleOpen(id)
            return state != State.FAILED
        }
        val target = PipeTarget.fromWire(type, b, 8, length, port) ?: return fail(PipeError.BAD_PROTOCOL)
        admitted(id)
        // Without the common relay bit the P4 reads RELAY_ON as 0: a relay OPEN is refused like one under RELAY_ON clear.
        if (!relayOn || caps and PipeWire.CAP_RELAY == 0L) return refuse(id, PipeError.SERVICE_OFF, now)
        val slot = (0 until RELAY_SLOTS).map { streams[it] }.firstOrNull { !it.live } ?: return refuse(id, PipeError.BUSY, now)
        admit(target)?.let { return refuse(id, it, now) }
        slot.reset()
        slot.id = id
        slot.state = StreamState.CONNECTING
        slot.target = target
        slot.peerLimit = limit
        slot.openedAt = now
        return true
    }

    private fun admitted(id: Int) {
        highestId = id
        opens++
    }

    /** An OPEN refused at admission: its record and OPEN_ERR. */
    private fun refuse(id: Int, error: PipeError, now: Long, console: Boolean = false): Boolean {
        require(error != PipeError.OTHER) { "OTHER is not a wire code" }
        streamEnd(StreamEnd(id, now, false, "open_err:${error.code}", false, 0, 0, console))
        return openError(id, error, now)
    }

    private fun openError(id: Int, error: PipeError, openedAt: Long): Boolean {
        outcome(Outcome.OPEN_ERR, error, openedAt)
        // 16 means "our flags say no": the P4 also gets a LINK_STATE with the current ones.
        if (error == PipeError.SERVICE_OFF) linkForced = true
        val b = ByteArray(2)
        put16(b, 0, error.code)
        return queue(PipeOp.OPEN_ERR, id, b, 2)
    }

    // ---- Engine → session: TCP side --------------------------------------------------------

    /** The stream's single TCP connect succeeded. false = the stream is gone: close the socket, send nothing. */
    fun connected(id: Int, now: Long): Boolean {
        val s = relay(id) ?: return false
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
        val s = relay(id) ?: return
        if (state != State.READY || s.state != StreamState.CONNECTING) return
        localEnd(s, error)
    }

    /**
     * Local relay stream failure (TCP error, VPN loss, destination change). Until its OPEN_OK has
     * started going out the device has seen no OPEN_OK, so it gets OPEN_ERR (purging the OPEN_OK);
     * after that, RESET. Nothing not yet started for the stream (OPEN_OK, CREDIT, FIN) goes out
     * first. The console is not a relay stream: see [consoleReset].
     */
    fun resetStream(id: Int, error: PipeError) {
        val s = relay(id) ?: return
        if (state != State.READY) return
        localEnd(s, error)
    }

    /** Free space for TCP reads on this stream; reads are never larger. */
    fun upSpace(id: Int): Int {
        val s = relay(id) ?: return 0
        return if (state == State.READY && s.state == StreamState.OPEN && !s.tcpEof) s.up.space else 0
    }

    fun tcpRead(id: Int, src: ByteArray, off: Int, n: Int): Int {
        if (upSpace(id) < n) return 0
        return relay(id)!!.up.push(src, off, n)
    }

    fun tcpEof(id: Int) {
        val s = relay(id) ?: return
        if (s.state == StreamState.OPEN) s.tcpEof = true
    }

    /** Copies bytes for the socket writer without consuming them. */
    fun downPeek(id: Int, dst: ByteArray): Int {
        val s = relay(id) ?: return 0
        if (state != State.READY || s.state != StreamState.OPEN) return 0
        return s.down.peek(dst, 0, dst.size)
    }

    /** A TCP write accepted [n] bytes: they are consumed (not proof of relay receipt). */
    fun downConsumed(id: Int, n: Int) {
        val s = relay(id) ?: return
        if (state != State.READY || s.state != StreamState.OPEN || n > s.down.size) return
        s.down.drop(n)
        s.consumed += n
    }

    /** The device's FIN has drained to the socket: time for `shutdownOutput()`. */
    fun shutdownDue(id: Int): Boolean {
        val s = relay(id) ?: return false
        return state == State.READY && s.state == StreamState.OPEN && s.peerFin && s.down.size == 0 && !s.outputShut
    }

    fun outputShutdown(id: Int) {
        relay(id)?.outputShut = true
    }

    // ---- Engine → session: console side ----------------------------------------------------

    /** Room for console records (whole records only: [consoleSend] takes all or nothing). */
    fun consoleSpace(): Int {
        val s = streams[CONSOLE_SLOT]
        return if (state == State.READY && s.state == StreamState.OPEN) s.up.space else 0
    }

    /** Queues whole console records (COMMAND/BINARY) for the P4: all [len] bytes or nothing. */
    fun consoleSend(data: ByteArray, off: Int = 0, len: Int = data.size): Boolean {
        val s = streams[CONSOLE_SLOT]
        if (state != State.READY || s.state != StreamState.OPEN || len <= 0 || len > s.up.space) return false
        s.up.push(data, off, len)
        return true
    }

    /**
     * Closes the console with CLOSE [reason] (0..5); unsent console bytes are dropped. The P4's
     * CLOSE_ACK must follow within 2 s. A LINK_STATE with our current flags follows the CLOSE.
     */
    fun consoleClose(reason: Int = PipeConsoleClose.NORMAL): Boolean {
        require(reason in 0..PipeConsoleClose.MAX) { "console CLOSE reasons are 0..5" }
        val s = streams[CONSOLE_SLOT]
        if (state != State.READY || s.state != StreamState.OPEN) return false
        purge(s.id, creditOnly = true)
        s.up.clear()
        s.state = StreamState.CLOSING
        s.closeReason = reason
        s.closeSentAt = -1
        linkForced = true
        val b = ByteArray(2)
        put16(b, 0, reason)
        return queue(PipeOp.CLOSE, s.id, b, 2)
    }

    /** Ends the console with a stream RESET (1 for a malformed P4 record). */
    fun consoleReset(error: PipeError = PipeError.BAD_PROTOCOL): Boolean {
        val s = streams[CONSOLE_SLOT]
        if (state != State.READY || s.state != StreamState.OPEN) return false
        localEnd(s, error)
        return state != State.FAILED
    }

    /** Our end of a stream: OPEN_ERR while the P4 has not seen OPEN_OK start, RESET after. */
    private fun localEnd(s: Stream, error: PipeError) {
        require(error != PipeError.OTHER) { "OTHER is not a wire code" }
        val id = s.id
        val okStarted = s.okSubmitted || controlStarted(PipeOp.OPEN_OK, id)
        val openedAt = s.openedAt
        if (okStarted) {
            record(s, "reset:${error.code}", byPeer = false)
            outcome(Outcome.LOCAL_RESET, error, openedAt)
            endStream(s, EndHow.LOCAL_RESET, error.code)
            val b = ByteArray(2)
            put16(b, 0, error.code)
            queue(PipeOp.RESET, id, b, 2)
        } else {
            record(s, "open_err:${error.code}", byPeer = false)
            endStream(s, EndHow.REFUSED, error.code)
            openError(id, error, openedAt)
        }
    }

    // ---- Timers ----------------------------------------------------------------------------

    /** Deadlines, LINK_STATE, connect timeouts and FIN after drain. false = the session is over. */
    fun tick(now: Long): Boolean {
        if (state == State.FAILED) return false
        if (state == State.AWAIT_HELLO && now - startedAt >= PipeWire.HELLO_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (assembling && now - assemblyAt >= PipeWire.REASSEMBLY_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (state != State.READY) return true
        if (!linkState(now)) return false
        for (s in streams) {
            when {
                !s.live -> {}
                s.state == StreamState.CONNECTING -> {
                    if (now - s.openedAt >= PipeWire.CONNECT_DEADLINE_MS) connectFailed(s.id, PipeError.CONNECT_TIMEOUT)
                }
                s.state == StreamState.CLOSING ->
                    if (s.closeSentAt >= 0 && now - s.closeSentAt >= PipeWire.CLOSE_ACK_DEADLINE_MS) return fail(PipeError.DEADLINE)
                // FIN only once every byte read from TCP has been submitted as DATA.
                s.okSubmitted && s.tcpEof && !s.finQueued && s.up.size == 0 -> {
                    s.finQueued = true
                    val b = ByteArray(4)
                    put32(b, 0, s.sent)
                    if (!queue(PipeOp.FIN, s.id, b, 4)) return false
                }
            }
            if (state == State.FAILED) return false
        }
        if (pingPending && now - pingAt >= PipeWire.PONG_DEADLINE_MS) return fail(PipeError.DEADLINE)
        if (now - lastRx >= PipeWire.SILENCE_MS) return fail(PipeError.DEADLINE)
        return true
    }

    /**
     * The P4's linkState() mirrored: our flags go out on change (or when forced after a 16 or our
     * console CLOSE), at most once a second from queue time; an unsent one is overwritten in place.
     */
    private fun linkState(now: Long): Boolean {
        val flags = localFlags
        if (flags == sentFlags && !linkForced) return true
        val b = ByteArray(4)
        put32(b, 0, flags.toLong())
        val queued = unstarted(PipeOp.LINK_STATE, 0)
        if (queued != null) {
            System.arraycopy(b, 0, queued.body, 0, 4)
        } else {
            if (linkSent && now - linkAt < PipeWire.LINK_STATE_SPACING_MS) return true
            if (!queue(PipeOp.LINK_STATE, 0, b, 4)) return false
            linkSent = true
            linkAt = now
        }
        sentFlags = flags
        linkForced = false
        return true
    }

    // ---- Phone → device: one submission at a time ------------------------------------------

    /**
     * Prepares the next TX value and returns its size, 0 when idle. A fresh frame first applies the
     * send-opportunity rules (CREDIT for every open stream, by ID, then the relay PING), then takes
     * the oldest control message, then round-robin DATA by stream ID within the P4's credit. The
     * same frame is returned until [accept]: the engine submits it and calls [accept] only when the
     * stack definitely took it; any other outcome fails the session. The sequence number is
     * consumed at [accept], so nothing prepared-but-unsent leaves a gap.
     */
    fun peek(out: ByteArray, now: Long): Int {
        if (pending) {
            System.arraycopy(packet, 0, out, 0, packetSize)
            return packetSize
        }
        if (versionDue) {
            val v = PipeWire.versionReset()
            System.arraycopy(v, 0, packet, 0, v.size)
            packetSize = v.size
            pending = true
            pendingControl = true
            pendingVersion = true
            System.arraycopy(packet, 0, out, 0, packetSize)
            return packetSize
        }
        if (state != State.READY && state != State.ENDING) return 0
        if (txSequence >= U32_MAX) {
            fail(PipeError.BAD_PROTOCOL)
            return 0
        }
        if (state == State.READY && !service(now)) return 0
        val room = value - HEADER
        val n: Int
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
            if (state != State.READY) return 0
            val s = nextData() ?: return 0
            val want = minOf(room.toLong(), s.peerLimit - s.sent, s.up.size.toLong()).toInt()
            n = s.up.peek(packet, HEADER, want)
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
        pendingVersion = false
        System.arraycopy(packet, 0, out, 0, packetSize)
        return packetSize
    }

    /** The stack accepted the frame from [peek]: consume its sequence and bytes. */
    fun accept(now: Long): Boolean {
        if (!pending) return false
        val n = packetSize - HEADER
        val id = get16(packet, 2)
        pending = false
        packet.fill(0, 0, packetSize)
        txSequence++
        if (pendingVersion) {
            pendingVersion = false
            versionDue = false
            finish(EndKind.VERSION, PipeError.UNSUPPORTED_VERSION)
            return true
        }
        if (!pendingControl) {
            val s = find(id)
            // A stream that ended while its DATA was being submitted keeps nothing to drop.
            if (s != null && s.state == StreamState.OPEN) {
                if (s.up.size < n) return fail(PipeError.BAD_PROTOCOL)
                s.up.drop(n)
                s.sent += n
                lastDataId = id
            }
            return true
        }
        val m = messages[front]
        m.offset += n
        if (m.offset == m.len) {
            front = (front + 1) % CONTROL_QUEUE
            count--
            sent(m, now)
        }
        return true
    }

    private fun sent(m: Message, now: Long) {
        val s = find(m.id)
        when (m.op) {
            PipeOp.HELLO_ACK -> helloAckSent = true
            PipeOp.OPEN_OK -> if (s != null && s.state == StreamState.OPEN) {
                s.receiveLimit = get32(m.body, 0)
                s.okSubmitted = true
            }
            PipeOp.CREDIT -> if (s != null && s.state == StreamState.OPEN) s.receiveLimit = get32(m.body, 0)
            PipeOp.CLOSE -> if (s != null && s.state == StreamState.CLOSING) s.closeSentAt = now
            PipeOp.RESET -> if (m.id == 0 && state == State.ENDING) finish(EndKind.LOCAL_RESET, PipeError.of(get16(m.body, 0)) ?: PipeError.PAUSED)
            else -> {}
        }
        m.body.fill(0, 0, m.len)
    }

    /**
     * Best-effort stream-0 RESET for a session that failed on our side; 0 when there is nothing
     * safe to send (the device ended it, HELLO_ACK never went out, or it ended by our own RESET or
     * version signal).
     */
    fun failureFrame(out: ByteArray): Int {
        val why = error ?: return 0
        if (state != State.FAILED || endKind != EndKind.FAILED || !helloAckSent || txSequence >= U32_MAX) return 0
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
            if (why != PipeError.OTHER) errorCode = why.code
            if (endKind == null) endKind = EndKind.FAILED
        }
        for (s in streams) {
            if (s.live) {
                record(s, "session_end", byPeer = failedByPeer)
                val id = s.id
                s.reset()
                if (s.console) console?.onConsoleEnd(id, EndHow.SESSION, why.code)
            }
        }
        count = 0
        pending = false
        versionDue = false
        pendingVersion = false
        assembling = false
        pingPending = false
        packet.fill(0)
        assembly.fill(0)
        for (m in messages) m.body.fill(0)
        return false
    }

    private fun finish(kind: EndKind, error: PipeError) {
        if (state == State.FAILED) return
        endKind = kind
        fail(error)
    }

    private fun versionSignal() {
        versionDue = true
        state = State.ENDING
        endKind = EndKind.VERSION
    }

    private fun reject(why: PipeError): Rx {
        fail(why)
        return Rx.REJECTED
    }

    /** The send-opportunity rules: CREDIT for every open stream, by ID, then the relay PING. */
    private fun service(now: Long): Boolean {
        var relayOpen = false
        for (s in streams.filter { it.state == StreamState.OPEN }.sortedBy { it.id }) {
            if (!s.console) relayOpen = true
            if (s.peerFin) continue // the P4 sends nothing more on it
            if (s.consumed > U32_MAX - WINDOW) return fail(PipeError.FLOW_VIOLATION)
            val limit = s.consumed + WINDOW
            if (limit > s.queuedLimit && (limit - s.queuedLimit >= PipeWire.CREDIT_COALESCE_BYTES || now - s.creditAt >= PipeWire.CREDIT_COALESCE_MS)) {
                val b = ByteArray(4)
                put32(b, 0, limit)
                if (!queue(PipeOp.CREDIT, s.id, b, 4)) return false
                s.queuedLimit = limit
                s.creditAt = now
            }
        }
        // A PING after 5 s without a P4 frame while an accepted relay stream is open.
        if (relayOpen && !pingPending && now - lastRx >= PipeWire.PING_IDLE_MS) return queuePing(now)
        return true
    }

    private fun queuePing(now: Long): Boolean {
        val b = ByteArray(4)
        random(b)
        pingCookie = get32(b, 0)
        pingAt = now
        pingPending = true
        return queue(PipeOp.PING, 0, b, 4)
    }

    /** Round-robin by stream ID: the next ID after the last sender that can send, else the lowest. */
    private fun nextData(): Stream? {
        var later: Stream? = null
        var lowest: Stream? = null
        for (s in streams) {
            if (s.state != StreamState.OPEN || !s.okSubmitted || s.up.size == 0 || s.peerLimit <= s.sent) continue
            if (lowest == null || s.id < lowest.id) lowest = s
            if (s.id > lastDataId && (later == null || s.id < later.id)) later = s
        }
        return later ?: lowest
    }

    private fun retired(id: Int): Boolean = id in 1..highestId && find(id) == null

    private fun record(s: Stream, how: String, byPeer: Boolean) =
        streamEnd(StreamEnd(s.id, s.openedAt, s.okSubmitted, how, byPeer, s.sent, s.received, s.console))

    /** [s] leaves the session: every not-yet-started message for it is dropped, then the slot is freed. */
    private fun endStream(s: Stream, how: EndHow, code: Int) {
        val id = s.id
        purge(id, creditOnly = false)
        s.reset()
        if (s.console) console?.onConsoleEnd(id, how, code)
    }

    private fun started(i: Int, m: Message): Boolean = m.offset > 0 || (i == 0 && pending && pendingControl && !pendingVersion)

    /** A control message of [op] for [id] has started going out (partly submitted or pending). */
    private fun controlStarted(op: PipeOp, id: Int): Boolean {
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.op == op && m.id == id && started(i, m)) return true
        }
        return false
    }

    private fun unstarted(op: PipeOp, id: Int): Message? {
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.op == op && m.id == id && !started(i, m)) return m
        }
        return null
    }

    /** Drops [id]'s not-yet-started messages (only its CREDITs with [creditOnly]). A started one stays. */
    private fun purge(id: Int, creditOnly: Boolean) {
        var kept = 0
        for (i in 0 until count) {
            val m = messages[(front + i) % CONTROL_QUEUE]
            if (m.id == id && !started(i, m) && (!creditOnly || m.op == PipeOp.CREDIT)) continue
            if (kept != i) {
                val dst = messages[(front + kept) % CONTROL_QUEUE]
                dst.op = m.op; dst.id = m.id; dst.len = m.len; dst.offset = m.offset
                System.arraycopy(m.body, 0, dst.body, 0, m.len)
            }
            kept++
        }
        for (i in kept until count) messages[(front + i) % CONTROL_QUEUE].body.fill(0)
        count = kept
    }

    private fun queue(op: PipeOp, id: Int, b: ByteArray, n: Int): Boolean {
        if (n > CONTROL_CAP) return fail(PipeError.BAD_PROTOCOL)
        // CREDIT (per stream), LINK_STATE, PONG (newest cookie) and UNSUPPORTED (newest op) are
        // snapshots: an unstarted one takes the newer body in place and keeps its position.
        if (op == PipeOp.CREDIT || (id == 0 && (op == PipeOp.LINK_STATE || op == PipeOp.PONG || op == PipeOp.UNSUPPORTED))) {
            unstarted(op, id)?.let { m ->
                System.arraycopy(b, 0, m.body, 0, n)
                m.len = n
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
