package com.hardwareone.console.ble

import com.hardwareone.console.pipe.ConsoleEvent
import com.hardwareone.console.pipe.ConsoleRecords
import com.hardwareone.console.pipe.ConsoleStreamHandle
import com.hardwareone.console.pipe.ConsoleStreamListener
import com.hardwareone.console.pipe.SendResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/**
 * The console stream inside the phone link session (firmware-009 §5.2, §5.3): the third
 * [ConsoleTransport], beside the GATT client. HardwareOne opens the stream (a type-4 OPEN) while
 * it offers the console and this phone wants it; the pipe hands it over as a
 * [ConsoleStreamHandle], which [adopt] binds. INFO, the stream's first record, makes it Ready.
 *
 * Inbound records map onto the [ConsoleTransport.Listener] the GATT path feeds:
 * - TEXT: one whole chain, as stream text ([ConsoleTransport.Listener.onText], terminated, so its
 *   last line goes out now);
 * - BLOB: a `fileread … bin` body ([ConsoleTransport.Listener.onBinary]);
 * - CARD: the bare card JSON ([ConsoleTransport.Listener.onCard]; there is no `#NOTIF ` prefix to strip);
 * - MIRROR: console lines only ([BleMessage.Kind.INCOMING]), never reply text: no capture, scrape
 *   or the auth sniffer reads them;
 * - ABORT: an "output not confirmed" line only. It names no command and follows a stall of at
 *   least 10 s, so the capture waiting now is not the one it cut: every capture ends on its own
 *   reply or its own timeout.
 *
 * Outbound, a refusal for want of credit is the existing refused semantics: [sendLine] returns 0
 * after saying why, [sendBinary] returns false. The stream's id is the console session's identity:
 * no de03 probe, no renewal resend. Everything here is in memory only, and nothing carries an
 * address. Threading: events arrive inline on the pipe's engine thread and are handed on there
 * (the listener must not block); calls come from any thread. The handle is never called under
 * [lock], so the engine's own lock and this one are never held in the opposite order.
 */
internal class PhoneLinkTransport(
    /** Monotonic milliseconds (elapsedRealtime in the app), for [lastTrafficAt]. */
    private val now: () -> Long,
) : ConsoleTransport {

    @Volatile private var listener: ConsoleTransport.Listener? = null

    override fun bind(listener: ConsoleTransport.Listener?) {
        this.listener = listener
    }

    override val kind: ConsoleTransport.Kind get() = ConsoleTransport.Kind.PHONE_LINK

    /** The phone link session is always encrypted (HW1-PIPE). */
    override val secure: Boolean get() = true

    @Volatile private var lineCap = ConsoleRecords.COMMAND_MAX
    @Volatile private var binCap = ConsoleRecords.BINARY_MAX

    /** INFO's `line`, at most [ConsoleRecords.COMMAND_MAX]. */
    override val lineCapacity: Int get() = lineCap

    /** INFO's `bin`, at most [ConsoleRecords.BINARY_MAX]: one OtaBleWire frame. */
    override val binaryCapacity: Int get() = binCap

    /** The link's ATT MTU (from [com.hardwareone.console.pipe.PhonePipe.ConsoleLink.mtu]), for Ready and DeviceInfo. */
    @Volatile var linkMtu: Int = 0

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    /** About the record bytes this stream carried (headers included), reset for each stream. */
    private val _traffic = MutableStateFlow(BleTraffic(0, 0))
    val traffic: StateFlow<BleTraffic> = _traffic.asStateFlow()

    /** Counts the stream's CREDIT grants: a sender refused with no credit waits for it to change. */
    private val _credit = MutableStateFlow(0L)
    val credit: StateFlow<Long> = _credit.asStateFlow()

    /** When result traffic (a COMMAND or BINARY out, TEXT or BLOB in) last passed, on [now]; 0 = never. */
    @Volatile var lastTrafficAt = 0L
        private set

    /**
     * Called (on the thread that saw it, after the state change) when the bound stream ended:
     * HardwareOne's CLOSE reason 1..5, or null for link loss, RESET or session end. Not for [close].
     */
    @Volatile var onStreamEnded: ((reason: Int?) -> Unit)? = null

    private val lock = Any()
    private var handle: ConsoleStreamHandle? = null // guarded by lock
    private var expecting = false // guarded by lock
    private var ready = false // guarded by lock
    private val seq = AtomicLong()

    /** A stream is bound, or one is expected: the console belongs to this transport. */
    val busy: Boolean get() = synchronized(lock) { handle != null || expecting }

    /** A stream is bound (opened by HardwareOne, INFO or not). */
    val hasStream: Boolean get() = synchronized(lock) { handle != null }

    /** Waiting for HardwareOne to open the stream, with none bound. */
    val expectingStream: Boolean get() = synchronized(lock) { expecting && handle == null }

    // --- Lifecycle (the facade drives it) ---------------------------------------------------

    /** HardwareOne is expected to open the stream (CONSOLE_WANTED is up and it offers the console): Securing. */
    fun expect() {
        synchronized(lock) {
            if (handle != null || expecting) return
            expecting = true
        }
        _deviceInfo.value = openingInfo()
        _state.value = ConnectionState.Securing(PIPE_NAME)
    }

    /** No stream is expected any more and none is bound: [failure] (shown) or Disconnected. */
    fun stopExpecting(failure: String? = null) {
        synchronized(lock) {
            if (!expecting || handle != null) return
            expecting = false
        }
        _deviceInfo.value = null
        _state.value = failure?.let { ConnectionState.Failed(it) } ?: ConnectionState.Disconnected
        if (failure != null) emitError(failure)
    }

    /**
     * The pipe opened [stream] (OPEN_OK): its records come here from now on. Called synchronously
     * where the pipe publishes it, before its first record. The stream's session starts signed out.
     */
    fun adopt(stream: ConsoleStreamHandle) {
        val old: ConsoleStreamHandle?
        synchronized(lock) {
            if (handle === stream) return
            old = handle
            handle = stream
            expecting = false
            ready = false
        }
        old?.setListener(null) // its late records must not reach the new session
        lineCap = ConsoleRecords.COMMAND_MAX
        binCap = ConsoleRecords.BINARY_MAX
        _traffic.value = BleTraffic(0, 0)
        // The state first: a record delivered inside setListener below must find the stream opening.
        _deviceInfo.value = openingInfo()
        _state.value = ConnectionState.Securing(PIPE_NAME)
        val sink = listener
        if (old != null) sink?.onTransportState(ConsoleTransport.Change.CLOSED)
        sink?.onTransportState(ConsoleTransport.Change.CHANNEL_STARTED)
        sink?.onTransportState(ConsoleTransport.Change.SIGNED_OUT)
        stream.setListener(StreamListener(stream))
    }

    /**
     * [stream] already started under another console (a facade that is going away): its INFO,
     * written once at OPEN_OK, went there, so this one would wait for it in vain, and HardwareOne's
     * session on it may still be logged in for that console. Taken away from that console and
     * closed at once (the phone's CLOSE), saying [info]; HardwareOne then opens a fresh, signed-out
     * stream. False, touching nothing, when it has not started or started here: adopt it.
     */
    fun closeIfStarted(stream: ConsoleStreamHandle, info: String): Boolean {
        if (!stream.started || isBound(stream)) return false
        stream.setListener(null)
        runCatching { stream.close() }
        emitInfo(info)
        return true
    }

    /**
     * The pipe cleared [stream] (null: whichever is bound) without its listener hearing of it.
     * Ends it as a link loss; a stream already ended is left alone.
     */
    fun release(stream: ConsoleStreamHandle?) {
        val h = synchronized(lock) { handle?.takeIf { stream == null || it === stream } } ?: return
        ended(h, reason = null)
    }

    /**
     * Forgets the bound stream without closing it or touching its listener (a newer console took
     * it over). Nothing is said and nothing is closed.
     */
    fun abandon() {
        synchronized(lock) {
            handle = null
            expecting = false
            ready = false
        }
        _deviceInfo.value = null
        _state.value = ConnectionState.Disconnected
    }

    /** The user's disconnect: the phone's CLOSE (reason 0). The phone link stays up. */
    override fun close() = closeStream(CLOSED_INFO)

    /** [close], saying [info] (null: nothing) once the console closed. Also ends an expected opening. */
    fun closeStream(info: String?) {
        val h: ConsoleStreamHandle?
        val wasExpecting: Boolean
        synchronized(lock) {
            h = handle
            wasExpecting = expecting
            handle = null
            expecting = false
            ready = false
        }
        if (h == null) {
            if (wasExpecting) {
                _deviceInfo.value = null
                _state.value = ConnectionState.Disconnected
                info?.let(::emitInfo)
            }
            return
        }
        h.setListener(null)
        runCatching { h.close() }
        signOff()
        info?.let(::emitInfo)
    }

    /**
     * [stream] is still bound and its INFO never came: the phone's CLOSE, saying [info]. HardwareOne
     * opens the console again (it reopens after the phone's CLOSE while CONSOLE_WANTED stays up).
     * False when that stream is gone or Ready.
     */
    fun closeIfNotReady(stream: ConsoleStreamHandle, info: String): Boolean {
        synchronized(lock) {
            if (handle !== stream || ready) return false
            handle = null
            expecting = false
        }
        stream.setListener(null)
        runCatching { stream.close() }
        signOff()
        emitInfo(info)
        return true
    }

    // --- Outbound -----------------------------------------------------------------------

    override fun sendLine(bytes: ByteArray): Long {
        val h = readyHandle()
        if (h == null) {
            emitError("Not connected.")
            return 0L
        }
        if (bytes.isEmpty()) {
            emitError("Empty command.")
            return 0L
        }
        val cap = lineCapacity
        if (bytes.size > cap) {
            emitError("Command too long for the phone link console (${bytes.size} > $cap bytes).")
            return 0L
        }
        // One CLI line, no line break (the phone-side rule): HardwareOne reads CR and LF as spaces anyway.
        val line = bytes.copyOf()
        for (i in line.indices) if (line[i] == CR || line[i] == LF) line[i] = SPACE
        val result = try {
            h.sendCommand(line)
        } catch (e: IllegalArgumentException) {
            null // not a line the record format takes
        } finally {
            line.fill(0) // a login line carries a password
        }
        return when (result) {
            SendResult.OK -> {
                noteTraffic()
                addTx(ConsoleRecords.HEADER + bytes.size)
                seq.incrementAndGet()
            }
            SendResult.NO_CREDIT -> {
                emitError(BUSY)
                0L
            }
            SendResult.CLOSED -> {
                emitError("Not connected.")
                0L
            }
            null -> {
                emitError("The phone link console cannot carry that command.")
                0L
            }
        }
    }

    override fun sendBinary(frame: ByteArray): Boolean {
        val h = readyHandle() ?: return false
        if (frame.size > binaryCapacity) return false
        // NO_CREDIT is a refusal like any other here: the OTA batch waits for [credit], then the checkpoint.
        if (runCatching { h.sendBinary(frame) }.getOrNull() != SendResult.OK) return false
        noteTraffic()
        addTx(ConsoleRecords.HEADER + frame.size)
        seq.incrementAndGet()
        return true
    }

    // --- Inbound ------------------------------------------------------------------------

    /** One per adopted stream: a replaced or closed stream's late records are dropped. */
    private inner class StreamListener(private val stream: ConsoleStreamHandle) : ConsoleStreamListener {
        override fun onEvent(event: ConsoleEvent) {
            if (isBound(stream)) deliver(event)
        }

        override fun onCreditAvailable() {
            if (isBound(stream)) _credit.update { it + 1 }
        }

        override fun onClosed(reason: Int?) = ended(stream, reason)
    }

    private fun isBound(stream: ConsoleStreamHandle): Boolean = synchronized(lock) { handle === stream }

    private fun deliver(event: ConsoleEvent) {
        val sink = listener
        when (event) {
            is ConsoleEvent.Info -> onInfo(event.json)
            is ConsoleEvent.Text -> {
                noteTraffic()
                addRx(event.message.length)
                sink?.onFrame()
                // One chain is one whole reply: terminate it so its last line goes out now.
                val text = event.message
                sink?.onText(if (text.endsWith("\n")) text else text + "\n", whole = false)
            }
            is ConsoleEvent.Blob -> {
                noteTraffic()
                addRx(event.bytes.size)
                sink?.onFrame()
                sink?.onBinary(event.bytes)
            }
            is ConsoleEvent.Card -> {
                addRx(event.json.length)
                sink?.onFrame() // the core puts back the watchdog a card-only frame cleared
                sink?.onCard(event.json)
            }
            is ConsoleEvent.Mirror -> {
                addRx(event.text.length)
                // Mirrored console output: shown, never read as a reply, a capture or a login.
                val lines = event.text.split('\n').toMutableList()
                if (lines.size > 1 && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)
                lines.forEach { sink?.onMessage(BleMessage(it.trimEnd('\r'), BleMessage.Kind.INCOMING)) }
            }
            // Says so only: ending the waiting capture would hand its late reply to the next one.
            ConsoleEvent.Abort -> emitInfo(ABORT_INFO)
        }
    }

    /** INFO: the stream is Ready. Its JSON names the board and firmware; never an address. */
    private fun onInfo(json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull()
        val model = o?.optString("model", "")?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
        val fw = o?.optString("fw", "")?.takeIf { it.isNotBlank() }
        val auth = o?.optBoolean("auth", true) ?: true
        lineCap = (o?.optInt("line", ConsoleRecords.COMMAND_MAX) ?: ConsoleRecords.COMMAND_MAX)
            .coerceIn(1, ConsoleRecords.COMMAND_MAX)
        binCap = (o?.optInt("bin", ConsoleRecords.BINARY_MAX) ?: ConsoleRecords.BINARY_MAX)
            .coerceIn(ConsoleRecords.BINARY_MIN, ConsoleRecords.BINARY_MAX)
        if (!synchronized(lock) { (handle != null).also { ready = it } }) return
        val mtu = linkMtu
        _deviceInfo.value = DeviceInfo(
            name = model,
            address = "",
            mtu = mtu,
            secure = true,
            firmware = fw,
            model = model,
            viaPipe = true,
        )
        _state.value = ConnectionState.Ready(model, mtu)
        emitInfo(if (auth) READY_LOGIN_INFO else READY_INFO)
    }

    /** [stream] ended ([reason] from HardwareOne's CLOSE, or null): signed out and closed. */
    private fun ended(stream: ConsoleStreamHandle, reason: Int?) {
        synchronized(lock) {
            if (handle !== stream) return
            handle = null
            expecting = false
            ready = false
        }
        stream.setListener(null)
        signOff()
        closeText(reason)?.let(::emitInfo)
        onStreamEnded?.invoke(reason)
    }

    /** The console's login and per-connection state end with the stream. */
    private fun signOff() {
        val sink = listener
        sink?.onTransportState(ConsoleTransport.Change.SIGNED_OUT)
        sink?.onTransportState(ConsoleTransport.Change.CLOSED)
        _deviceInfo.value = null
        _state.value = ConnectionState.Disconnected
    }

    private fun readyHandle(): ConsoleStreamHandle? = synchronized(lock) { handle?.takeIf { ready } }

    private fun openingInfo() = DeviceInfo(name = PIPE_NAME, address = "", secure = true, viaPipe = true)

    private fun noteTraffic() {
        lastTrafficAt = now().coerceAtLeast(1L)
    }

    private fun addRx(n: Int) = _traffic.update { it.copy(rxBytes = it.rxBytes + ConsoleRecords.HEADER + n) }
    private fun addTx(n: Int) = _traffic.update { it.copy(txBytes = it.txBytes + n) }

    private fun emitInfo(text: String) { listener?.onMessage(BleMessage(text, BleMessage.Kind.INFO)) }
    private fun emitError(text: String) { listener?.onMessage(BleMessage(text, BleMessage.Kind.ERROR)) }

    companion object {
        /** How the console names the device while the stream opens (INFO then names the board). */
        const val PIPE_NAME = LegacyGattTransport.PIPE_DEVICE_NAME
        private const val DEFAULT_MODEL = "HardwareOne"

        const val READY_LOGIN_INFO = "Console open over the phone link. Log in with:  login <username> <password>"
        const val READY_INFO = "Console open over the phone link."
        const val CLOSED_INFO = "Console closed. The phone link stays up."
        const val ABORT_INFO = "Output not confirmed: HardwareOne stopped sending that reply part-way."
        const val BUSY = "HardwareOne is still taking in earlier commands, so this one was not sent. Try again in a moment."

        const val CLOSE_ERROR_INFO = "Console error; reconnecting"
        const val CLOSE_RENEWED_INFO = "Session renewed; log in again"
        const val CLOSE_CONSOLE_OFF_INFO = "Console turned off on the device"
        const val CLOSE_REVOKED_INFO = "Signed out by the device"
        const val STREAM_ENDED_INFO = "Console closed: its stream on the phone link ended."

        /** HardwareOne's CLOSE reasons on the console (firmware-009 §5.1, §5.3). */
        const val CLOSE_ERROR = 1
        const val CLOSE_RENEWED = 2
        const val CLOSE_CONSOLE_OFF = 3
        const val CLOSE_NOT_WANTED = 4
        const val CLOSE_REVOKED = 5

        /** The console line for an end with [reason]; null when there is nothing to say (CLOSE 4: we let go). */
        fun closeText(reason: Int?): String? = when (reason) {
            CLOSE_ERROR -> CLOSE_ERROR_INFO
            CLOSE_RENEWED -> CLOSE_RENEWED_INFO
            CLOSE_CONSOLE_OFF -> CLOSE_CONSOLE_OFF_INFO
            CLOSE_NOT_WANTED -> null
            CLOSE_REVOKED -> CLOSE_REVOKED_INFO
            else -> STREAM_ENDED_INFO
        }

        private const val CR: Byte = 0x0d
        private const val LF: Byte = 0x0a
        private const val SPACE: Byte = 0x20
    }
}
