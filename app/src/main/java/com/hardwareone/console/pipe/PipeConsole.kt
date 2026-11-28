package com.hardwareone.console.pipe

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import org.json.JSONObject

/**
 * The phone's end of the app console carried by the phone link (pipe slot 2): transport-ready,
 * not yet wired to the app's console screen. One process-wide instance lives in
 * [PhonePipe.console]; each [PipeEngine] binds to it while it runs.
 *
 * What it does:
 *  - [setWanted] drives CONSOLE_WANTED (HELLO_ACK and LINK_STATE). While it is off the P4's console
 *    OPEN gets OPEN_ERR 16; turning it off while the console is open makes the P4 close it (CLOSE 4).
 *    While it is on the P4 opens the console by itself whenever it offers one (CONSOLE_OFFERED, set
 *    only for a secret made by `phone pair new`): the phone never opens streams. Default: off.
 *  - Inbound records are validated and reassembled ([PipeRecords.Assembler]: INFO first, MORE
 *    chains up to 4608 B, ABORT, unknown types skipped) and published on [events]; a malformed
 *    record ends the stream with RESET 1. The INFO fields are kept in [info].
 *  - [sendCommand] / [sendBinary] build one COMMAND / BINARY record and queue it. Records move
 *    into the session's 4 KiB console window as the P4's credit frees room (all of a record or
 *    nothing); a bounded outbox ([OUTBOX_RECORDS] / [OUTBOX_BYTES]) holds the rest. A record is
 *    accepted only while the stream is [State.OPEN]; queued records die with their stream and are
 *    never replayed on a later one.
 *  - [close] sends the phone's own console CLOSE (0..5; the P4 must answer within 2 s). The P4 then
 *    waits: it reopens after 2, 5 and 10 s while CONSOLE_WANTED stays on, and at once when it rises
 *    again (BLE_PhonePipeConsole.cpp `settle`). To stop the console for good, [setWanted] (false).
 *  - The P4's CLOSE reasons arrive as [Event.Ended] (1 error, 2 renewed, 3 console off on the
 *    device, 4 not wanted, 5 signed out by the device); the P4 reopens after 1 (backoff), 2 and 5
 *    (at once), 3 (when offered again) and 4 (when wanted again).
 *
 * Threading: every public member may be called from any thread. [state] and [info] are StateFlows;
 * [events] is an ordered queue for ONE collector. It keeps at most [EVENT_BUFFER] data events for
 * a slow collector and drops the oldest data event beyond that (the P4 is paced only by credit,
 * which the phone grants as soon as bytes arrive), but never a lifecycle event ([Event.Opened],
 * [Event.Ended]): losing one would leave the collector ignoring a whole stream or signed in on a
 * dead one. Events wait in the queue until collected. Callbacks from the session run under the engine lock and take only
 * this object's own lock (engine → console, never the reverse); public calls release that lock
 * before they reach the engine.
 *
 * Privacy: console traffic may hold credentials (a `login` line). Nothing here logs; buffers are
 * zeroed when they are consumed or the stream ends.
 */
class PipeConsole : PipeSession.ConsoleSink {
    enum class State {
        /** CONSOLE_WANTED is off: the phone refuses the console. */
        OFF,
        /** Wanted, but there is no ready link or the device does not offer the console. */
        NOT_OFFERED,
        /** Wanted and offered; waiting for the device's OPEN. */
        OPENING,
        /** The stream is open: records flow both ways. */
        OPEN,
    }

    /** The INFO record: the stream's first record, compact JSON. Fields are null when absent. */
    class Info(val raw: String) {
        private val json: JSONObject? = runCatching { JSONObject(raw) }.getOrNull()
        val version: Int? get() = json?.optInt("v", -1)?.takeIf { it >= 0 }
        val firmware: String? get() = json?.optString("fw", null)
        val model: String? get() = json?.optString("model", null)
        /** The longest COMMAND the device takes (511). */
        val lineMax: Int? get() = json?.optInt("line", -1)?.takeIf { it >= 0 }
        /** The longest BINARY the device takes (489). */
        val binaryMax: Int? get() = json?.optInt("bin", -1)?.takeIf { it >= 0 }
        val authenticated: Boolean? get() = json?.takeIf { it.has("auth") }?.optBoolean("auth")
        val resume: Boolean? get() = json?.takeIf { it.has("resume") }?.optBoolean("resume")
    }

    sealed class Event {
        /** A new stream's INFO (also in [info]). */
        class Opened(val info: Info) : Event()
        /** One TEXT message: one whole chain, UTF-8 (it may have split across records). */
        class Text(val data: ByteArray) : Event() {
            val text: String get() = String(data, Charsets.UTF_8)
        }
        /**
         * One BLOB chain, whole: a binary message. Since request ids it is self-describing — the
         * `@<id> out <len>` header line, then the raw bytes of a `fileread … bin` window — and is
         * tied to its request by that id, not paired with the TEXT reply after it.
         */
        class Blob(val data: ByteArray) : Event()
        /** A CARD: the bare notification JSON object. */
        class Card(val json: String) : Event()
        /** One MIRROR record (a mirror buffer, or a piece of at most 512 B of a longer one). */
        class Mirror(val data: ByteArray) : Event()
        /** ABORT cut an open chain: its output is not confirmed; [partial] is what had arrived. */
        class Abort(val chainType: Int, val partial: ByteArray) : Event()
        /**
         * The stream ended. [how] and [code]: the P4's CLOSE reason ([PipeConsoleClose]) or RESET
         * error, our CLOSE or RESET (1 after a malformed record), or SESSION with the link's error.
         */
        class Ended(val how: PipeSession.EndHow, val code: Int) : Event()
    }

    enum class Send {
        QUEUED,
        /** The console is not open: nothing was queued. */
        NOT_OPEN,
        /** The outbox is full: try again once earlier records have left. */
        FULL,
        /** Not a valid record (empty, too long, a newline, no OTA marker). */
        INVALID,
    }

    /** What an engine offers the console (implemented by [PipeEngine]; calls take the engine lock). */
    interface Link {
        /** [wanted] changed: apply it to the running session (LINK_STATE). */
        fun consoleWanted(wanted: Boolean)
        /** Records are waiting: move what fits into the session and send. */
        fun consoleKick()
        /** Send our console CLOSE with [reason]. */
        fun consoleClose(reason: Int): Boolean
    }

    private val lock = Any()
    private var link: Link? = null // lock
    private var wantedValue = false // lock
    private var ready = false // lock: a READY session exists
    private var offered = false // lock
    private var streamId = 0 // lock: the open console stream, 0 = none
    private val outbox = ArrayDeque<ByteArray>() // lock
    private var outboxBytes = 0 // lock
    private val assembler = PipeRecords.Assembler() // lock

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _info = MutableStateFlow<Info?>(null)
    /** The open stream's INFO; null before it arrives and once the stream ends. */
    val info: StateFlow<Info?> = _info.asStateFlow()
    private val eventLock = Any()
    private val eventQueue = ArrayDeque<Event>() // eventLock
    private var dataEvents = 0                   // eventLock: queued events other than Opened/Ended
    private val eventSignal = Channel<Unit>(Channel.CONFLATED)

    /** The stream's events, in order, for one collector (see the class comment). */
    val events: Flow<Event> = flow {
        while (true) {
            eventSignal.receive()
            while (true) {
                val e = synchronized(eventLock) {
                    eventQueue.removeFirstOrNull()?.also { if (!isLifecycle(it)) dataEvents-- }
                } ?: break
                emit(e)
            }
        }
    }

    private fun isLifecycle(e: Event) = e is Event.Opened || e is Event.Ended

    /** Queue [e] for the collector. A data event beyond [EVENT_BUFFER] drops the oldest data event. */
    private fun emitEvent(e: Event) {
        synchronized(eventLock) {
            if (!isLifecycle(e)) {
                if (dataEvents >= EVENT_BUFFER) {
                    val it = eventQueue.iterator()
                    while (it.hasNext()) {
                        if (!isLifecycle(it.next())) { it.remove(); dataEvents--; break }
                    }
                }
                dataEvents++
            }
            eventQueue.addLast(e)
        }
        eventSignal.trySend(Unit)
    }

    private val trafficBytes = java.util.concurrent.atomic.AtomicLong(0)

    /** Console record bytes moved either way since process start (a wake-lock activity signal; no content). */
    val traffic: Long get() = trafficBytes.get()

    private val sentBytes = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Console record bytes the phone sent to the device since process start: commands and uploads,
     * the activity that keeps the console's wake lock. Device output alone does not.
     */
    val sentTraffic: Long get() = sentBytes.get()

    /** Records wait for room in the console stream (under the engine lock, like [drainTo]). */
    internal val hasOutbox: Boolean get() = synchronized(lock) { outbox.isNotEmpty() }

    /** CONSOLE_WANTED as last set (default false). */
    val wanted: Boolean get() = synchronized(lock) { wantedValue }

    /** Turns CONSOLE_WANTED on or off (see the class comment). */
    fun setWanted(wanted: Boolean) {
        val l = synchronized(lock) {
            if (wantedValue == wanted) return
            wantedValue = wanted
            publishLocked()
            link
        }
        l?.consoleWanted(wanted)
    }

    /** One CLI line as a COMMAND record (1..511 UTF-8 bytes, no newline). */
    fun sendCommand(line: String): Send {
        val record = runCatching { PipeRecords.command(line) }.getOrNull() ?: return Send.INVALID
        return enqueue(record)
    }

    /** One OTA frame (13..489 bytes starting `00 'HW1OTA' 01`) as a BINARY record. */
    fun sendBinary(frame: ByteArray): Send {
        val record = runCatching { PipeRecords.binary(frame) }.getOrNull() ?: return Send.INVALID
        return enqueue(record)
    }

    /** The phone's own console CLOSE ([PipeConsoleClose] 0..5). Queued records are dropped. */
    fun close(reason: Int = PipeConsoleClose.NORMAL): Boolean {
        require(reason in 0..PipeConsoleClose.MAX) { "console CLOSE reasons are 0..5" }
        val l = synchronized(lock) {
            if (streamId == 0) return false
            clearOutboxLocked()
            link
        } ?: return false
        return l.consoleClose(reason)
    }

    private fun enqueue(record: ByteArray): Send {
        val l = synchronized(lock) {
            if (streamId == 0 || _state.value != State.OPEN) {
                record.fill(0)
                return Send.NOT_OPEN
            }
            if (outbox.size >= OUTBOX_RECORDS || outboxBytes + record.size > OUTBOX_BYTES) {
                record.fill(0)
                return Send.FULL
            }
            outbox.addLast(record)
            outboxBytes += record.size
            link
        }
        l?.consoleKick()
        return Send.QUEUED
    }

    // ---- Engine side ----------------------------------------------------------------------

    /** An engine starts serving this console (replaces any earlier one). */
    internal fun bind(l: Link) = synchronized(lock) { link = l }

    internal fun unbind(l: Link) = synchronized(lock) {
        if (link === l) {
            link = null
            ready = false
            offered = false
            publishLocked()
        }
    }

    /** The session's link state, after every engine change (under the engine lock). */
    internal fun linkState(ready: Boolean, offered: Boolean) = synchronized(lock) {
        if (this.ready == ready && this.offered == offered) return
        this.ready = ready
        this.offered = offered
        publishLocked()
    }

    /** Moves queued records into [session] while they fit whole (under the engine lock). */
    internal fun drainTo(session: PipeSession) = synchronized(lock) {
        while (true) {
            val next = outbox.firstOrNull() ?: break
            if (session.consoleId != streamId || !session.consoleSend(next)) break
            outbox.removeFirst()
            outboxBytes -= next.size
            trafficBytes.addAndGet(next.size.toLong())
            sentBytes.addAndGet(next.size.toLong())
            next.fill(0)
        }
    }

    override fun onConsoleOpen(id: Int) = synchronized(lock) {
        clearOutboxLocked()
        assembler.reset()
        streamId = id
        _info.value = null
        publishLocked()
    }

    override fun onConsoleBytes(data: ByteArray, off: Int, len: Int): Boolean = synchronized(lock) {
        trafficBytes.addAndGet(len.toLong())
        assembler.feed(data, off, len) { d -> deliver(d) }
    }

    override fun onConsoleEnd(id: Int, how: PipeSession.EndHow, code: Int) = synchronized(lock) {
        if (id != streamId) return
        streamId = 0
        clearOutboxLocked()
        assembler.reset()
        _info.value = null
        emitEvent(Event.Ended(how, code))
        publishLocked()
    }

    private fun deliver(d: PipeRecords.Delivery) {
        when (d.kind) {
            PipeRecords.Kind.INFO -> {
                val info = Info(String(d.data, Charsets.UTF_8))
                _info.value = info
                emitEvent(Event.Opened(info))
            }
            PipeRecords.Kind.TEXT -> emitEvent(Event.Text(d.data))
            PipeRecords.Kind.BLOB -> emitEvent(Event.Blob(d.data))
            PipeRecords.Kind.CARD -> emitEvent(Event.Card(String(d.data, Charsets.UTF_8)))
            PipeRecords.Kind.MIRROR -> emitEvent(Event.Mirror(d.data))
            PipeRecords.Kind.ABORT -> emitEvent(Event.Abort(d.chainType, d.data))
        }
    }

    private fun clearOutboxLocked() {
        for (r in outbox) r.fill(0)
        outbox.clear()
        outboxBytes = 0
    }

    private fun publishLocked() {
        _state.value = when {
            !wantedValue -> State.OFF
            streamId != 0 && ready -> State.OPEN
            ready && offered -> State.OPENING
            else -> State.NOT_OFFERED
        }
    }

    companion object {
        const val OUTBOX_RECORDS = 16
        /** Sixteen of the longest records (a 511-byte COMMAND is 515 bytes). */
        const val OUTBOX_BYTES = OUTBOX_RECORDS * (PipeRecords.HEADER + PipeRecords.COMMAND_MAX)
        const val EVENT_BUFFER = 256
    }
}
