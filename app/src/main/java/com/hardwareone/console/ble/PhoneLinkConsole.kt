package com.hardwareone.console.ble

import com.hardwareone.console.pipe.PipeConsole
import com.hardwareone.console.pipe.PipeConsoleClose
import com.hardwareone.console.pipe.PipeRecords
import com.hardwareone.console.pipe.PipeSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The app console over the phone link's console stream ([PipeConsole], pipe slot 2), as the
 * second link under [ConsoleCore]. [BleManager] owns one and switches to it with [attach].
 *
 * Mapping (BLE_Server.cpp `bleSendToSession`, BLE_PhonePipeConsole.cpp `pipeConsoleWrite`):
 *  - Every message the device sends the session (a request's framed reply `@<id> ok|err …`, its
 *    printed lines `@<id> out …`, an unframed session notice) is one TEXT chain →
 *    [ConsoleCore.onMessage], the path of one reassembled Secure Channel message. A reply is one
 *    chain (the executor keeps it under the 4608 B chain cap), so a request sees it whole.
 *  - `fileread … bin`: a BLOB chain `@<id> out <len>\n` + the window's bytes →
 *    [ConsoleCore.onBinaryMessage], tied to its request by the id; the `fileread` JSON follows as
 *    that request's framed `ok` TEXT reply.
 *  - CARD: the bare card JSON → [ConsoleCore.onCard]. MIRROR: `outble` / `blesend` output →
 *    [ConsoleCore.onMirror] (console only). Neither is an answer, so neither clears the watchdog.
 *  - ABORT of a TEXT chain → [ConsoleCore.onCutReply]. ABORT of a BLOB chain needs nothing: the
 *    device counts the body as not sent and answers the same `fileread` in base64 instead
 *    (System_Filesystem.cpp: a failed bleSendBinaryToSession falls through).
 *  - Outbound: a request is one COMMAND record `@<id> <line>` (1..[commandCapacity] bytes, the
 *    prefix included; a newline is sent as a space, as the device itself maps CR/LF on the
 *    direct link), an OTA frame one BINARY record (never framed, never answered).
 *    Both keep their order through one local queue that feeds [PipeConsole]'s bounded outbox and
 *    waits (never drops) while it is FULL: the device paces the stream with credit, so a burst of
 *    OTA frames is held here until it has room rather than failing.
 *  - The pipe's own channel encrypts and authenticates the stream: the device treats this
 *    session as confidential (`bleSessionConfidential`), so file verbs, `fileread … bin` and OTA
 *    work here with no Secure Channel v1 and no `blesecret`.
 *
 * Session: each new stream starts signed out ([PipeConsole.Event.Opened]); its end (any CLOSE,
 * a RESET, the link going down) signs out and unwinds requests through [ConsoleCore.reset]. The
 * device reopens the stream by itself while CONSOLE_WANTED stays on.
 *
 * Threading: [attach] / [detach] / [write] / [writeOta] from any thread (the app calls them on the
 * main thread); stream events are handled in order on [scope]'s collector. No lock of ours is held
 * while calling into [PipeConsole] (its callbacks run under the engine lock), so the lock order
 * engine → console is never inverted. [onChange] runs on the collector after a state change.
 */
class PhoneLinkConsole(
    private val console: PipeConsole,
    private val core: ConsoleCore,
    private val timers: ConsoleCore.Timers,
    scope: CoroutineScope,
    private val onChange: () -> Unit,
) {
    private val lock = Any()
    @Volatile var attached = false
        private set
    /** The stream is open and its INFO arrived: commands may be sent. */
    @Volatile var open = false
        private set
    @Volatile var info: PipeConsole.Info? = null
        private set

    private sealed class Out(val size: Int) {
        class Command(val line: String) : Out(PipeRecords.HEADER + line.toByteArray(Charsets.UTF_8).size)
        class Binary(val frame: ByteArray) : Out(PipeRecords.HEADER + frame.size)
    }
    private val pending = ArrayDeque<Out>() // lock
    private var draining = false            // lock: one drainer at a time keeps the order
    private var epoch = 0                   // lock: bumped when a stream ends; stale writes die

    init {
        // The console's only collector (its events are a queue, not a broadcast).
        scope.launch { console.events.collect { handle(it) } }
    }

    /**
     * The longest request line the device takes on this stream (INFO `line`, 511), the `@<id> `
     * prefix included: the device reads the prefix into the same 511-byte line (BLE_Server.cpp).
     */
    val commandCapacity: Int
        get() = (info?.lineMax ?: PipeRecords.COMMAND_MAX).coerceIn(1, PipeRecords.COMMAND_MAX)

    /** The longest OTA chunk: INFO `bin` (489) less the frame head, i.e. the firmware's 477. */
    val otaChunkCapacity: Int
        get() = ((info?.binaryMax ?: PipeRecords.BINARY_MAX).coerceAtMost(PipeRecords.BINARY_MAX) - PipeRecords.OTA_HEAD)
            .coerceIn(1, PipeRecords.OTA_CHUNK_MAX)

    /**
     * Ask for the console (CONSOLE_WANTED). The device opens it when it offers one; a stream that
     * is already open (wanted earlier in this process) is taken over as it is, signed out.
     */
    fun attach() {
        if (attached) return
        attached = true
        console.setWanted(true)
        val st = console.state.value
        val i = console.info.value
        if (st == PipeConsole.State.OPEN && i != null && !open) {
            info = i
            open = true
            core.signOut()
            core.emitInfo("Console open over the phone link. Log in with:  login <username> <password>")
        }
        onChange()
    }

    /** Let the console go (CONSOLE_WANTED off: the device closes it with 4). The pipe and relay stay up. */
    fun detach() {
        if (!attached) return
        attached = false
        console.setWanted(false)
        endSession()
        onChange()
    }

    /** One request line as a COMMAND record. false = not sent (the reason is on the console). */
    fun write(command: String): Boolean {
        val line = command.replace('\n', ' ')
        val n = line.toByteArray(Charsets.UTF_8).size
        if (n == 0) return false
        if (n > commandCapacity) {
            core.emitError("Command too long for the phone link ($n > $commandCapacity bytes).")
            return false
        }
        return queue(Out.Command(line))
    }

    /** One OTA payload frame as a BINARY record (no reply; the caller checkpoints with `otawrite status`). */
    fun writeOta(offset: Long, payload: ByteArray): Boolean {
        if (payload.isEmpty() || payload.size > otaChunkCapacity) return false
        val frame = runCatching { PipeRecords.otaFrame(offset, payload) }.getOrNull() ?: return false
        return queue(Out.Binary(frame))
    }

    private fun queue(out: Out): Boolean {
        synchronized(lock) {
            if (!open) {
                core.emitError("Not connected.")
                return false
            }
            if (pending.size >= LOCAL_MAX) {
                core.emitError("The phone link is busy; try again in a moment.")
                return false
            }
            pending.addLast(out)
        }
        drain()
        return true
    }

    private val drainLater = Runnable { drain() }

    /**
     * Moves queued records into [PipeConsole] in order while it accepts them. One drainer at a
     * time keeps the order; a record queued while the drainer is finishing is picked up by the
     * re-check after [draining] clears (otherwise its own [drain] call saw a drainer and left,
     * and nobody would send it until the next write).
     */
    private fun drain() {
        while (true) {
            val mine = synchronized(lock) {
                if (draining) return
                draining = true
                epoch
            }
            var emptied = false
            try {
                emptied = drainRun(mine)
            } finally {
                synchronized(lock) { draining = false }
            }
            if (!emptied) return // waiting for credit (a retry is posted), or the stream is gone
            if (synchronized(lock) { epoch != mine || pending.isEmpty() }) return
        }
    }

    /** One drainer's run. true = it stopped because nothing was left to send. */
    private fun drainRun(mine: Int): Boolean {
        while (true) {
            val next = synchronized(lock) { if (epoch != mine) null else pending.firstOrNull() } ?: return true
            // Called without our lock: PipeConsole takes its own, then the engine's.
            val r = when (next) {
                is Out.Command -> console.sendCommand(next.line)
                is Out.Binary -> console.sendBinary(next.frame)
            }
            when (r) {
                PipeConsole.Send.QUEUED -> {
                    synchronized(lock) { if (epoch == mine && pending.firstOrNull() === next) pending.removeFirst() }
                    core.addTx(next.size)
                }
                PipeConsole.Send.FULL -> {
                    // Wait for the device's credit to drain the outbox; never drop a record.
                    timers.remove(drainLater)
                    timers.postDelayed(drainLater, RETRY_MS)
                    return false
                }
                PipeConsole.Send.INVALID -> {
                    synchronized(lock) { if (epoch == mine && pending.firstOrNull() === next) pending.removeFirst() }
                    core.emitError("The phone link refused a malformed record.")
                }
                PipeConsole.Send.NOT_OPEN -> {
                    // The stream is gone; its Ended event unwinds the session.
                    synchronized(lock) { if (epoch == mine) pending.clear() }
                    return false
                }
            }
        }
    }

    private fun handle(e: PipeConsole.Event) {
        when (e) {
            is PipeConsole.Event.Opened -> {
                // A new stream: a reopen after a renewal starts from nothing.
                if (open) endSession()
                info = e.info
                if (!attached) return
                open = true
                core.signOut()
                core.emitInfo("Console open over the phone link. Log in with:  login <username> <password>")
                onChange()
            }
            is PipeConsole.Event.Text -> {
                if (!open) return
                core.addRx(e.data.size)
                core.beginFrame()
                core.onMessage(e.data)
            }
            is PipeConsole.Event.Blob -> {
                if (!open) return
                core.addRx(e.data.size)
                core.beginFrame()
                core.onBinaryMessage(e.data)
            }
            is PipeConsole.Event.Card -> {
                if (!open) return
                core.addRx(e.json.length)
                core.onCard(e.json)
            }
            is PipeConsole.Event.Mirror -> {
                if (!open) return
                core.addRx(e.data.size)
                core.onMirror(String(e.data, Charsets.UTF_8))
            }
            is PipeConsole.Event.Abort -> {
                if (!open) return
                core.beginFrame()
                if (e.chainType == PipeRecords.TEXT) core.onCutReply(e.partial)
            }
            is PipeConsole.Event.Ended -> {
                val was = open
                endSession()
                info = null
                if (was && attached) core.emitInfo(endText(e.how, e.code))
                onChange()
            }
        }
    }

    /** The stream is over: sign out, drop what was queued, unwind requests. */
    private fun endSession() {
        synchronized(lock) {
            epoch++
            pending.clear()
        }
        timers.remove(drainLater)
        if (!open) return
        open = false
        core.signOut()
        core.reset()
    }

    companion object {
        /** Records held here beyond [PipeConsole]'s outbox: one OTA burst (20) plus its checkpoint, with room. */
        const val LOCAL_MAX = 64
        private const val RETRY_MS = 15L

        /** The console line for a stream end, in the device's terms (BLE_PhonePipeConsole.cpp `settle`). */
        fun endText(how: PipeSession.EndHow, code: Int): String = when (how) {
            PipeSession.EndHow.PEER_CLOSE -> when (code) {
                PipeConsoleClose.ERROR -> "Phone link console closed by HardwareOne (error); it reopens shortly. You are signed out."
                PipeConsoleClose.RENEWED -> "Phone link console renewed by HardwareOne; it reopens signed out."
                PipeConsoleClose.CONSOLE_OFF -> "HardwareOne turned its console on the phone link off (bleconsole off)."
                PipeConsoleClose.NOT_WANTED -> "Phone link console detached."
                PipeConsoleClose.REVOKED -> "HardwareOne signed this console out; it reopens signed out."
                // Firmware 1.0: a reason this app does not know means "closed with an error".
                in (PipeConsoleClose.MAX + 1)..Int.MAX_VALUE ->
                    "Phone link console closed with an error (reason $code); it reopens shortly. You are signed out."
                else -> "Phone link console closed by HardwareOne. You are signed out."
            }
            PipeSession.EndHow.SESSION -> "The phone link went down; the console returns when it reconnects. You are signed out."
            else -> "Phone link console stream ended; it reopens shortly. You are signed out."
        }
    }
}
